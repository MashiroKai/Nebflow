// LLM 失败卡片（卡片批 2026-11-21；风格重做 2026-11-21；第 3 轮 2026-11-21：聚合键改层级+模型、
// 图标化压缩文案、大字主信息置顶）。
// 非阻塞。出卡 = 后端 llmFailure 组快照帧；收卡 = llmFailureRecovered 帧（组清空）。
// 聚合键 = 层级 + 模型（作者裁定）：同层级同模型的多个代理只出一张卡，卡上列出受影响代理。
// 视觉语言照 askuser 卡（chat.css）：卡面 `.option-box`；主标题 `.option-q`（大字，置顶）；
// 层级/分类/风险档一行小字（`.perm-reason` + `.perm-risk-badge`）；按钮 `.option-cancel`（等待）
// + `.option-confirm`（换模型，L3 主行动）。图标全部取仓内 lucide 既有名（data-lucide，PascalCase 导出）。
// 「换模型」经注入的 saveModel（= modelPanel.saveSlotPreferredModel，同一写入口）落盘；
// 「等待」不发任何答复（引擎自己退避续跑）。纯视图模型与 DOM 渲染分离，便于 node 测试。
import { copyToClipboard } from './clipboard.js';
import { nfIconEl } from './iconButtons.js';

/** 失败分类 → 中文标签 + 风险档（徽标颜色类 lv-1 / lv-2，同权限卡）。 */
const FAILURE_CLASS = {
  'llm-transient': { label: '临时故障', level: 2 },
  'llm-overloaded': { label: '过载', level: 1 },
  'llm-ratelimit': { label: '限流', level: 1 },
  'llm-auth': { label: '鉴权失败', level: 2 },
  'llm-timeout': { label: '超时', level: 1 },
  'llm-network': { label: '网络不可达', level: 2 },
  // 窗口受限·等待恢复型（provider-notice-card-unify 批 2026-11-23）：卡面只给
  // 窗口时段 + 恢复预期 + 「去设置」；等待/换模型动作都不给（规则 = 等待不降级）。
  'llm-schedule-window': { label: '窗口受限', level: 1 },
};

/** 时段窗受限卡的分类线值（与后端 LlmFailureCard.ScheduleWindowClass 同键）。 */
export const SCHEDULE_WINDOW_CLASS = 'llm-schedule-window';

/** 失败层级 → 中文标签 + 图标（根 = 主代理，团队成员 = 团队，子任务 = 委派）。 */
const LAYER = {
  root: { label: '主代理', icon: 'orbit' },
  team: { label: '团队成员', icon: 'users' },
  subtask: { label: '子任务', icon: 'network' },
};

/** 错误摘要截断上限（卡片只给一行摘要，完整原文在面板错误帧与日志里）。 */
export const SUMMARY_MAX = 120;
/** 代理名列表最多直接展示的个数，超出折叠为「等 N 个」。 */
export const AGENTS_SHOW_MAX = 3;

/** 聚合键：层级 + 模型（与后端 LlmFailureCard 的组键同构）。 */
export function llmFailureKey(layer, modelRef) {
  return `${layer || 'root'}|${modelRef || ''}`;
}

/**
 * 纯视图模型：把 llmFailure 组快照帧映射为卡片展示字段（无 DOM）。
 * @param {{layer?: string, modelRef?: string, noAttempt?: boolean, agents?: string[], summary?: string, rawError?: string, error?: string, detail?: string, failureClass?: string, windowDesc?: string, httpStatus?: number|string, statusCode?: number|string, status?: number|string, sessionId?: string, runId?: string, timestamp?: number|string, time?: number|string, ts?: number|string, createdAt?: number|string}} msg
 */
export function buildLlmFailureModel(msg) {
  const layer = LAYER[msg && msg.layer] ? msg.layer : 'root';
  const modelRef = String((msg && msg.modelRef) || '');
  const noAttempt = Boolean(msg && msg.noAttempt);
  const agents = Array.isArray(msg && msg.agents) ? msg.agents.map(String).filter(Boolean) : [];
  const rawOriginal = String((msg && (msg.rawError ?? msg.error ?? msg.detail ?? msg.summary)) || '');
  const raw = String((msg && msg.summary) || rawOriginal).replace(/\s+/g, ' ').trim();
  const summary = raw.length > SUMMARY_MAX ? raw.slice(0, SUMMARY_MAX - 1) + '…' : raw;
  // 完整摘要（不截断）：卡面只给一行紧凑摘要（作者令 2026-11-29 18:45：主原因简洁），
  // 全量脱敏原文进 title（悬停可展开——「必要时展开脱敏详情」的落点，完整事实不丢）。
  const summaryFull = raw;
  const cls = String((msg && msg.failureClass) || '');
  const meta = FAILURE_CLASS[cls] || { label: cls || '未分类', level: 1 };
  const shown = agents.slice(0, AGENTS_SHOW_MAX);
  const more = agents.length - shown.length;
  const agentsText = agents.length === 0
    ? ''
    : shown.join('、') + (more > 0 ? ` 等 ${agents.length} 个` : '');
  // 窗口受限型：不可用时段描述（后端 windowDesc，如 "06:00-01:00"）。
  const windowDesc = String((msg && msg.windowDesc) || '');
  const isWindow = cls === SCHEDULE_WINDOW_CLASS;
  const rawHttp = msg && (msg.httpStatus ?? msg.statusCode ?? msg.status);
  const httpStatus = rawHttp !== undefined && rawHttp !== null && String(rawHttp).trim() !== ''
    ? String(rawHttp).trim()
    : '';
  const sessionId = msg && msg.sessionId ? String(msg.sessionId).trim() : '';
  const runId = msg && msg.runId ? String(msg.runId).trim() : '';
  const rawTime = msg && (msg.timestamp ?? msg.time ?? msg.ts ?? msg.createdAt);
  const timestamp = rawTime !== undefined && rawTime !== null && String(rawTime).trim() !== ''
    ? String(rawTime).trim()
    : '';
  return {
    key: llmFailureKey(layer, modelRef),
    layer,
    layerLabel: LAYER[layer].label,
    layerIcon: LAYER[layer].icon,
    modelRef,
    provider: providerOfModelRef(modelRef),
    noAttempt,
    isWindow,
    windowDesc,
    title: noAttempt ? '未发起请求：候选模型暂不可用' : `${modelRef || '未知模型'} 调用失败`,
    failureClass: cls,
    failureLabel: meta.label,
    level: meta.level,
    agents,
    agentsText,
    summary: summary || '（无错误摘要）',
    summaryFull: summaryFull || '',
    rawError: rawOriginal,
    httpStatus,
    sessionId,
    runId,
    timestamp,
    waitLabel: '等待',
    switchLabel: '换模型',
  };
}

/**
 * 拼装「复制」按钮写入剪贴板的完整错误信息（纯函数，无 DOM）：
 * 至少含提供方／模型、错误类别、HTTP 状态（有则带）、原始错误正文（多行原样、不截断）、
 * 会话／run 标识与时间（卡片数据里有就带）。
 * @param {object} msg
 */
export function formatLlmFailureCopyText(msg) {
  const m = buildLlmFailureModel(msg);
  const lines = [];
  if (m.provider) lines.push(`提供方：${m.provider}`);
  lines.push(`模型：${m.modelRef || (m.noAttempt ? '未发起请求（候选模型暂不可用）' : '未知模型')}`);
  const clsSuffix = m.failureClass && m.failureClass !== m.failureLabel ? ` (${m.failureClass})` : '';
  lines.push(`错误类别：${m.failureLabel}${clsSuffix}`);
  if (m.httpStatus) lines.push(`HTTP 状态：${m.httpStatus}`);
  lines.push(`层级：${m.layerLabel}`);
  if (m.agents.length) lines.push(`受影响代理：${m.agents.join('、')}`);
  if (m.isWindow && m.windowDesc) lines.push(`受限窗口：${m.windowDesc}`);
  if (m.sessionId) lines.push(`会话标识：${m.sessionId}`);
  if (m.runId) lines.push(`Run 标识：${m.runId}`);
  if (m.timestamp) lines.push(`时间：${m.timestamp}`);
  lines.push('原始错误：');
  lines.push(m.rawError || '（无）');
  return lines.join('\n');
}

/** 窗口受限型卡标题（provider + 窗口）：「provider 模型窗口受限」。 */
export function buildWindowTitle(modelRef, windowDesc) {
  const ref = String(modelRef || '未知模型');
  const win = String(windowDesc || '');
  return win ? `${ref} 当前时段不可用（${win}）` : `${ref} 当前时段不可用`;
}

/** 模型引用 → provider 段（"UTSC/glm-5.3-flash" → "UTSC"；无 / 时整串即 provider）。 */
export function providerOfModelRef(modelRef) {
  const ref = String(modelRef || '');
  const i = ref.indexOf('/');
  return (i > 0 ? ref.slice(0, i) : ref).trim();
}

const WEEKDAY_CN = ['', '周一', '周二', '周三', '周四', '周五', '周六', '周日'];

/** unavailableWindows 段列表 → 展示串（空 = 未配置窗口；days 缺席 = 每天）。 */
export function formatWindows(windows) {
  const list = Array.isArray(windows) ? windows : [];
  if (!list.length) return '未配置窗口';
  return list.map((w) => {
    const seg = `${String(w.from || '')}-${String(w.to || '')}`;
    const days = Array.isArray(w.days) && w.days.length
      ? w.days.map((d) => WEEKDAY_CN[d] || '').filter(Boolean).join('、')
      : '';
    return days ? `${seg}（${days}）` : `${seg}（每天）`;
  }).join('；');
}

/**
 * 卡内快捷预设（作者 09:48 增量令：一键清除窗口 / 一键改常用预设如仅深夜 01-06）。
 * windows 为该预设落盘的段列表；label = 按钮面，applyLabel = 确认条里的目标描述。
 */
export const WINDOW_PRESETS = [
  { id: 'clear', label: '清除窗口', applyLabel: '无（随时可用）', windows: [] },
  { id: 'night', label: '仅深夜 01:00-06:00', applyLabel: '01:00-06:00（每天）', windows: [{ from: '01:00', to: '06:00' }] },
];

/** 卡片 DOM 查找（同层级同模型至多一张）。 */
export function findLlmFailureCard(root, key) {
  if (!root || !key) return null;
  return Array.from(root.querySelectorAll('.llm-failure-card')).find((el) => el.dataset.cardKey === key) || null;
}

/** 切换成功后脚注停留多久再淡出（毫秒）。下次该组成功（llmFailureRecovered）仍会即时清除。 */
export const SWITCH_FADE_MS = 4000;
/** 淡出动画时长（毫秒，须与 css `.llm-failure-card.is-fading` 的 transition 一致）。 */
export const FADE_OUT_MS = 300;

/**
 * 点按是否落在「控件区」（按钮 / 下拉 / 复制钮 / 关闭钮 / 动作行）。
 * @param {{closest?: (sel: string) => any}} target 事件目标（DOM 元素；无 closest 视为非控件）
 */
export function isLlmFailureControlTarget(target) {
  return !!(target && typeof target.closest === 'function'
    && target.closest('.llm-failure-actions, .llm-failure-copy, .llm-failure-close, .llm-failure-window, button, select, option'));
}

/**
 * 已消失（用户点按消失 / 关闭钮）的组键集合——同组在本次失败期内不再复出；
 * llmFailureRecovered 收到该组后清除（下次真正失败才会再出卡）。纯内存口径，与卡片本身一致（不落盘）。
 */
export function createLlmDismissStore() {
  const keys = new Set();
  return {
    has: (key) => keys.has(key),
    add: (key) => { if (key) keys.add(key); },
    clear: (key) => { keys.delete(key); },
    size: () => keys.size,
  };
}

/** 生成一个 lucide 图标占位（由挂载后的 createIconsIn 替换为 SVG）。 */
function iconEl(name, cls) {
  const i = document.createElement('i');
  i.setAttribute('data-lucide', name);
  i.className = cls ? `llm-failure-ico ${cls}` : 'llm-failure-ico';
  i.setAttribute('aria-hidden', 'true');
  return i;
}

/**
 * 渲染卡片。结构（大字在上，细节在下）：
 *   标题（大字 .option-q：图标 + 「模型 调用失败」）
 *   元信息行（.perm-reason：风险档 L# · 层级图标+标签 · 分类）
 *   代理行（小字：受影响代理名）
 *   摘要（小字，单行省略）
 *   按钮行（等待 · 模型下拉 + 换模型）
 *   状态（小字：自动重试中 / 结果提示）
 * 窗口受限型（m.isWindow，provider-notice-card-unify 批 2026-11-23）：卡面换成——
 *   标题「provider 当前时段不可用（窗）」+ 元信息行 + 恢复预期一行 + 卡内设置区
 *   （当前 unavailableWindows + 快捷动作「清除窗口 / 仅深夜 01:00-06:00」，每个动作
 *   先出确认条、二次确认才写；写入走 deps.saveWindows = 设置面板同一 saveProviderWithAck
 *   链路）+ 「去设置」（高级编辑跳转）；等待/换模型都不给（规则 = 等待不降级）。
 *   窗口结束/服务商恢复 = 引擎重试成功 ⇒ llmFailureRecovered 收卡（自动清卡，无需人工）。
 * 消失途径（2026-12-01 作者报「点一下就消失了」：收掉整卡点击即关，改为显式关闭控件）：
 *   · 标题行右侧关闭钮（.llm-failure-close）⇒ 消失；
 *   · 换模型成功 ⇒ 脚注「已切换」后 SWITCH_FADE_MS 自动淡出；下次该组成功（llmFailureRecovered）即时清除。
 * 每种消失都经 deps.onDismiss(key) 通知宿主，宿主记入 dismiss store，同组不再复出。
 * @param {object} msg llmFailure 组快照帧
 * @param {{saveModel: (agent: string, modelRef: string) => Promise<any>, modelRefs: () => string[], onDismiss?: (key: string) => void, openSettings?: () => void,
 *   copyText?: (text: string) => Promise<boolean | void> | boolean | void,
 *   showToast?: (message: string, type?: string) => void,
 *   getWindows?: (provider: string) => Array<{from:string, to:string, days?:number[]}>,
 *   saveWindows?: (provider: string, windows: Array<{from:string, to:string, days?:number[]}>) => Promise<boolean>}} deps
 * @returns {HTMLElement}
 */
export function renderLlmFailureCard(msg, deps) {
  const m = buildLlmFailureModel(msg);
  const box = document.createElement('div');
  box.className = 'option-box llm-failure-card';
  box.dataset.cardType = 'llmFailure';
  box.dataset.cardKey = m.key;
  box.dataset.layer = m.layer;
  box.dataset.model = m.modelRef;
  if (m.isWindow) {
    box.dataset.windowRestricted = 'true';
    box.dataset.provider = providerOfModelRef(m.modelRef);
  }

  let gone = false;
  const dismiss = () => {
    if (gone) return;
    gone = true;
    if (deps && typeof deps.onDismiss === 'function') deps.onDismiss(m.key);
    box.remove();
  };
  const fadeOut = () => {
    if (gone) return;
    gone = true;
    if (deps && typeof deps.onDismiss === 'function') deps.onDismiss(m.key);
    box.classList.add('is-fading');
    setTimeout(() => box.remove(), FADE_OUT_MS);
  };

  // 标题：大字主信息（同 .option-q）+ 右侧「复制」与「关闭」控件。窗口受限型 = 时段不可用标题。
  const q = document.createElement('div');
  q.className = 'option-q llm-failure-title';
  const titleText = document.createElement('span');
  titleText.className = 'llm-failure-title-text';
  titleText.textContent = m.isWindow ? buildWindowTitle(m.modelRef, m.windowDesc) : m.title;
  q.append(
    iconEl(m.isWindow ? 'clock' : 'triangle-alert', 'llm-failure-ico-title'),
    titleText
  );

  const headActions = document.createElement('div');
  headActions.className = 'llm-failure-head-actions';

  const bCopy = document.createElement('button');
  bCopy.type = 'button';
  bCopy.className = 'llm-failure-copy';
  bCopy.setAttribute('aria-label', '复制错误信息');
  bCopy.title = '复制错误信息';
  const copyLabel = document.createElement('span');
  copyLabel.textContent = '复制';
  bCopy.append(iconEl('copy'), copyLabel);
  let copyTimer = null;
  const notifyToast = (message, type) => {
    const fn = (deps && typeof deps.showToast === 'function')
      ? deps.showToast
      : (typeof window !== 'undefined' && typeof window.__showToast === 'function' ? window.__showToast : null);
    if (fn) fn(message, type);
  };
  bCopy.onclick = async (e) => {
    e.stopPropagation();
    const payload = formatLlmFailureCopyText(msg);
    let copied = false;
    try {
      if (deps && typeof deps.copyText === 'function') {
        const res = await deps.copyText(payload);
        copied = res !== false;
      } else {
        copied = await copyToClipboard(payload);
      }
    } catch {
      copied = false;
    }
    if (copyTimer) clearTimeout(copyTimer);
    if (copied) {
      bCopy.classList.remove('is-copy-failed');
      bCopy.classList.add('is-copied');
      copyLabel.textContent = '已复制';
      notifyToast('已复制', 'success');
      copyTimer = setTimeout(() => {
        bCopy.classList.remove('is-copied');
        copyLabel.textContent = '复制';
        copyTimer = null;
      }, 1500);
    } else {
      bCopy.classList.remove('is-copied');
      bCopy.classList.add('is-copy-failed');
      copyLabel.textContent = '复制失败';
      notifyToast('复制失败', 'error');
      copyTimer = setTimeout(() => {
        bCopy.classList.remove('is-copy-failed');
        copyLabel.textContent = '复制';
        copyTimer = null;
      }, 2000);
    }
  };

  const bClose = document.createElement('button');
  bClose.type = 'button';
  bClose.className = 'llm-failure-close ds-close-btn';
  bClose.setAttribute('aria-label', '关闭');
  bClose.title = '关闭';
  const closeIc = nfIconEl('delete', 12);
  if (closeIc) bClose.replaceChildren(closeIc);
  bClose.onclick = (e) => { e.stopPropagation(); dismiss(); };
  headActions.append(bCopy, bClose);
  q.append(headActions);

  // 元信息：风险档徽标 + 层级 + 分类（小字，同 .perm-reason 语言）。
  const reason = document.createElement('div');
  reason.className = 'perm-reason llm-failure-reason';
  const badge = document.createElement('span');
  badge.className = `perm-risk-badge lv-${m.level}`;
  badge.textContent = `L${m.level}`;
  badge.title = `风险档 L${m.level}`;
  const layer = document.createElement('span');
  layer.className = 'llm-failure-layer';
  layer.append(iconEl(m.layerIcon), document.createTextNode(m.layerLabel));
  const label = document.createElement('span');
  label.className = 'perm-reason-label';
  label.textContent = m.failureLabel;
  reason.append(badge, layer, label);

  // 代理行（小字）。
  const agents = document.createElement('div');
  agents.className = 'llm-failure-agents';
  agents.hidden = !m.agentsText;
  agents.append(iconEl('users'), document.createTextNode(m.agentsText));

  // 摘要（小字，单行省略；完整原文进 title——悬停展开脱敏详情）。
  const sum = document.createElement('div');
  sum.className = 'llm-failure-summary';
  sum.textContent = m.summary;
  if (m.summaryFull && m.summaryFull !== m.summary) sum.title = m.summaryFull;

  // 状态行（小字）。
  const status = document.createElement('div');
  status.className = 'llm-failure-status';
  status.append(iconEl('loader-2', 'llm-failure-spin'), document.createTextNode('自动重试中'));
  const setStatus = (icon, text) => {
    status.textContent = '';
    status.append(iconEl(icon, icon === 'loader-2' ? 'llm-failure-spin' : ''), document.createTextNode(text));
  };

  // 按钮行：等待（文字次级）｜ 模型下拉 + 换模型（主行动）。
  const row = document.createElement('div');
  row.className = 'option-btn-row llm-failure-actions';

  const bWait = document.createElement('button');
  bWait.type = 'button';
  bWait.className = 'option-cancel';
  bWait.append(iconEl('hourglass'), document.createTextNode(m.waitLabel));
  bWait.onclick = () => setStatus('hourglass', '已选择等待，引擎继续自动重试');

  const right = document.createElement('div');
  right.className = 'llm-failure-switch';
  const pick = document.createElement('select');
  pick.className = 'llm-failure-pick';
  pick.setAttribute('aria-label', m.switchLabel);
  const refs = (deps && deps.modelRefs && deps.modelRefs()) || [];
  refs.forEach((r) => {
    const opt = document.createElement('option');
    opt.value = r;
    opt.textContent = r;
    pick.appendChild(opt);
  });
  const bSwitch = document.createElement('button');
  bSwitch.type = 'button';
  bSwitch.className = 'option-confirm';
  bSwitch.append(iconEl('repeat'), document.createTextNode(m.switchLabel));
  bSwitch.onclick = async () => {
    if (!pick.value || !deps || typeof deps.saveModel !== 'function') return;
    bSwitch.disabled = true;
    try {
      // 同一层级同一模型的所有代理一并切换（组级语义）。
      const targets = m.agents.length ? m.agents : [''];
      for (const a of targets) await deps.saveModel(a, pick.value);
      setStatus('check', `已切换为 ${pick.value}`);
    } catch (e) {
      bSwitch.disabled = false;
      setStatus('triangle-alert', `切换失败：${e && e.message ? e.message : e}`);
      return;
    }
    bSwitch.disabled = false;
    // 切换成功：脚注出现后短暂停留再淡出（下次该组成功仍会即时清除）。
    box.classList.add('is-switched');
    setTimeout(fadeOut, SWITCH_FADE_MS);
  };
  right.append(pick, bSwitch);

  row.append(bWait, right);

  if (m.isWindow) {
    // 窗口受限·等待恢复型：不给等待/换模型（规则 = 等待不降级，时间闸等不来但窗口
    // 结束自愈）。状态行 = 恢复预期；动作行 = 「去设置」（设置→服务商，调 unavailableWindows）。
    status.textContent = '';
    status.append(iconEl('hourglass', 'llm-failure-spin-off'), document.createTextNode('窗口结束后自动恢复，引擎会自动重试'));

    // 卡内直接设置（作者 09:48 增量令「卡片上应该要可以直接设置」）：
    //   ① 卡内显示该 provider 当前 unavailableWindows + 快捷动作（清除 / 深夜预设）；
    //   ② 写入走 deps.saveWindows（= 设置面板同一条 saveProviderWithAck 链路），
    //      每个动作先落确认条、二次确认才写（作者级配置变更防误触）；
    //   ③ 写入生效后 configData/providerGroups 更新 ⇒ 引擎重试成功 ⇒
    //      llmFailureRecovered 自动清卡（复用既有恢复闭环，零新定时器）；
    //   ④ 「去设置」保留（高级编辑入口）。
    const providerId = providerOfModelRef(m.modelRef);
    const canWrite = !!(deps && typeof deps.saveWindows === 'function');
    const readWindows = () => {
      if (deps && typeof deps.getWindows === 'function') {
        try { return deps.getWindows(providerId) || []; } catch (e) { return []; }
      }
      return [];
    };
    let current = readWindows();

    const winBox = document.createElement('div');
    winBox.className = 'llm-failure-window';
    const winLabel = document.createElement('div');
    winLabel.className = 'llm-failure-window-label';
    winLabel.append(iconEl('sliders-horizontal'), document.createTextNode('窗口设置'));
    const winValue = document.createElement('div');
    winValue.className = 'llm-failure-window-value';
    const paintValue = () => { winValue.textContent = `当前：${formatWindows(current)}`; };
    paintValue();

    // 确认条（二次确认；不写就是零变化）。
    let pending = null;
    const confirmBar = document.createElement('div');
    confirmBar.className = 'llm-failure-window-confirm';
    confirmBar.hidden = true;
    const confirmText = document.createElement('div');
    confirmText.className = 'llm-failure-window-confirm-text';
    const bNo = document.createElement('button');
    bNo.type = 'button';
    bNo.className = 'option-cancel';
    bNo.textContent = '取消';
    const bYes = document.createElement('button');
    bYes.type = 'button';
    bYes.className = 'option-confirm llm-failure-window-yes';
    bYes.textContent = '确认';
    const disarm = () => { pending = null; confirmBar.hidden = true; };
    const arm = (preset) => {
      if (!canWrite) return;
      pending = preset;
      confirmText.textContent = `把 ${providerId} 的不可用窗口改为「${preset.applyLabel}」，确认？`;
      confirmBar.hidden = false;
    };
    bNo.onclick = (e) => { e.stopPropagation(); disarm(); };
    bYes.onclick = async (e) => {
      e.stopPropagation();
      if (!pending || !canWrite) return;
      const preset = pending;
      bYes.disabled = true;
      try {
        const okSaved = await deps.saveWindows(providerId, preset.windows);
        if (!okSaved) {
          setStatus('triangle-alert', '保存失败，窗口配置未改动');
          bYes.disabled = false;
          return;
        }
        current = readWindows();
        paintValue();
        setStatus('check', '已更新窗口配置，引擎重试成功后自动清卡');
        disarm();
      } catch (err) {
        setStatus('triangle-alert', `保存失败：${err && err.message ? err.message : err}`);
      } finally {
        bYes.disabled = false;
      }
    };
    confirmBar.append(confirmText, bNo, bYes);

    const quick = document.createElement('div');
    quick.className = 'option-btn-row llm-failure-quick-row';
    for (const preset of WINDOW_PRESETS) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'option-cancel llm-failure-quick';
      b.dataset.preset = preset.id;
      b.textContent = preset.label;
      b.disabled = !canWrite;
      b.onclick = (e) => { e.stopPropagation(); arm(preset); };
      quick.appendChild(b);
    }

    const actions = document.createElement('div');
    actions.className = 'option-btn-row llm-failure-actions';
    const bSettings = document.createElement('button');
    bSettings.type = 'button';
    bSettings.className = 'option-confirm';
    bSettings.append(iconEl('settings'), document.createTextNode('去设置'));
    bSettings.onclick = (e) => {
      e.stopPropagation();
      if (deps && typeof deps.openSettings === 'function') deps.openSettings();
    };
    actions.append(bSettings);
    winBox.append(winLabel, winValue, quick, confirmBar);
    box.append(q, reason, agents, sum, winBox, status, actions);
    return box;
  }

  box.append(q, reason, agents, sum, row, status);
  return box;
}
