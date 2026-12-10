// nodeData.js — Project / Node / Flow Map 数据与契约常量的单一来源。
//
// 契约：project-node-contract 设计件（内部留档）（Backend #28 0b）。
// 所有 REST 端点与 WS 事件路径集中在本文件，前端据此对接后端。
//
//   GET /api/projects → {projects:[{name,workspace,agentFile,description,createdAt}]}
//   GET /api/projects/<name>/flow-map → NodeList 载荷 {nodes[],worktrees[],chains?[],meta}
//     （链级抽象 P0：chains = 顶层旁挂条件键 [{id,title,entries,ends,memberIds}]，
//     title 后端三级推导下发；节点 payload 条件键 chainId——可能缺失，缺失 = 孤立
//     节点。旧后端无这两键，前端零派生优雅降级）
//     未挂载 → 404 {error}
//   GET /api/projects/<name>/flow-map/archive → Flow Archive 分批 {batches[],ttlMs,count}
//     （裁定④「TTL 分开」批：归档面板后端数据源；显示窗 24h）未挂载 → 404 {error}
//   GET /api/projects/<name>/agent.md → {content}（项目不存在/无 AGENTS.md → 404；旧 .nebflow/Agent.md 兼容回落）
//   PUT /api/projects/<name>/agent.md → body {content} → {saved:true}（写回工作区根 AGENTS.md）
// WS 事件广播帧 {type,project,nodeId,node}：
//   nodeCreated / nodeUpdated / nodeCompleted / nodeRemoved

import { authHeaders } from './flowHelpers.js';
import { noteAuthRejected } from './sessionGate.js';

// ── 契约常量（与 Backend #28 0b 对齐）──────────────────────
export const API = {
  // 项目列表（契约 §1）：GET /api/projects → {projects:[...]}
  projects: '/api/projects',
  // 某项目 Flow Map 快照（契约 §3 NodeList 载荷）：GET /api/projects/<name>/flow-map；未挂载 404
  flowMap: (name) => `/api/projects/${encodeURIComponent(name)}/flow-map`,
  // 节点结果全文（20260904 归档详情窗「全文完整显示」；20260905 载荷收敛后为
  // 结果全文的两条按需通道之一——另一条 = NodeList(detail=<nodeId>) 工具参数；
  // 快照/事件载荷只带 hasResult 标记（元数据 only），全文仅此端点按需提供；
  // 未挂载/无节点 404
  nodeResult: (name, nodeId) => `/api/projects/${encodeURIComponent(name)}/flow-map/nodes/${encodeURIComponent(nodeId)}/result`,
  // Per-node changed-file diff report (file-diff feature): GET →
  // {nodeId,generatedAt,root,files:[...]}. The engine computes and persists it
  // at node completion (<workspace>/.nebflow/file-changes/<nodeId>.json); this
  // endpoint is a pure disk read. Not mounted / no report (legacy nodes, zero
  // changes) → 404 (the frontend silently skips the diff section).
  nodeFileChanges: (name, nodeId) => `/api/projects/${encodeURIComponent(name)}/flow-map/nodes/${encodeURIComponent(nodeId)}/file-changes`,
  // Flow Archive 分批内容（裁定④「TTL 分开」批 2026-09-07）：归档面板数据源——
  // GET → {batches:[{id,archivedAt,completedAt,members:[NodePayload 元数据]}],ttlMs,count}；
  // 服务端按显示窗（24h）过滤聚合；未挂载 404
  flowMapArchive: (name) => `/api/projects/${encodeURIComponent(name)}/flow-map/archive`,
  // Git 可视化只读数据面（gitviz-mvp 批 2026-11-19；设计稿 §七 数据来源表
  // 「端点声明 = nodeData.js API 对象」/「后端挂载点 = ProjectsRoutes.scala:25」）。
  // GET → {state:'ok', root, head, lanes, refs[], commits[], edges[], heatmap, digest}；
  // 只读路由，零写面（后端只用 git log / for-each-ref / rev-list / merge-base）。
  // 未挂载 / 不是 git 工作树 → state:'not-a-repo'（前端在视图内给错误态，不 404）。
  gitGraph: (name, opts) => {
    const q = new URLSearchParams();
    if (opts && Number.isFinite(opts.limit)) q.set('limit', String(opts.limit));
    if (opts && Number.isFinite(opts.lanes)) q.set('lanes', String(opts.lanes));
    if (opts && Number.isFinite(opts.heatDays)) q.set('heatDays', String(opts.heatDays));
    const s = q.toString();
    return `/api/projects/${encodeURIComponent(name)}/git-graph${s ? `?${s}` : ''}`;
  },
  // 变更申请与验收队列（P4 双面板真实数据面）
  projectChanges: (name, target) => {
    const base = `/api/projects/${encodeURIComponent(name)}/changes`;
    return target ? `${base}?target=${encodeURIComponent(target)}` : base;
  },
  projectChangeAction: (name, changeId, action) =>
    `/api/projects/${encodeURIComponent(name)}/changes/${encodeURIComponent(changeId)}/${action}`,
  projectCleanupPlan: (name) =>
    `/api/projects/${encodeURIComponent(name)}/cleanup-plan`,
  // 项目 AGENTS.md（契约 §1）：GET 读 → {content} / PUT 存 → body {content} → {saved:true}；
  // URL 不变，磁盘读写工作区根 AGENTS.md（旧 .nebflow/Agent.md 由后端回落兼容）
  agentFile: (name) => `/api/projects/${encodeURIComponent(name)}/agent.md`,
  // 链控三端点（chainview 批 2026-10-01 · 引擎面契约，见 ProjectsRoutes 的
  // `chainControlRoute`）：POST /api/projects/<name>/chains/<chainId>/{pause|resume|cancel}
  //   · 需 auth；路径相对 Router("/api") 挂载
  //   · 成功 200 → {chainId,title,status,memberIds,pausedAt,cancelledAt}
  //   · 失败 404 → {error:"<码>: <可行动说明>"}（CHAIN_NOT_FOUND / CHAIN_SINGLE_MEMBER /
  //     CHAIN_CANCELLED）；每条成功腿另广播一帧 `chainState`（WS 单点，前端据此刷新）
  chainControl: (name, chainId, action) =>
    `/api/projects/${encodeURIComponent(name)}/chains/${encodeURIComponent(chainId)}/${action}`,
  // 项目描述写穿（台账 #920 2026-10-27，#917 工具面的面板侧补全）：
  // POST /api/projects/<name>/description，body {description}（空串 = 清空）
  //   · 成功 200 → {saved:true}（幂等同值腿另带 unchanged:true，零写入不发帧）
  //   · 404 → {error}（项目不存在 / 名字非法）；成功腿广播 projectDescriptionUpdated 帧
  projectDescription: (name) => `/api/projects/${encodeURIComponent(name)}/description`,
  // 项目硬卸载（unmount-console 面板批 2026-11-02，与 Project 工具 action="unmount"
  // 同一条引擎通路）：POST /api/projects/<name>/unmount（零 body）
  //   · 成功 200 → {project,chainsCancelled,nodesCancelled,sessionsCancelled,
  //     delegatesCancelled,unmountedAt,alreadyUnmounted}；成功腿广播 projectUnmounted 帧
  //   · 404 → {error}（不存在/未挂载/排空超时中止——挂载面零触碰，重试安全）
  projectUnmount: (name) => `/api/projects/${encodeURIComponent(name)}/unmount`,
  // 卸载态项目恢复挂载（同批，与 Project 工具 action="remount" 同一通路）：
  // POST /api/projects/<name>/remount（零 body）
  //   · 成功 200 → {project,remountedAt,alreadyMounted}；成功腿广播 projectRemounted 帧
  //   · 404 → {error}（不存在/已归档/挂载失败——卸载态保持，重试安全）
  projectRemount: (name) => `/api/projects/${encodeURIComponent(name)}/remount`,
  // 在飞工作计数（同批）：GET /api/projects/<name>/inflight →
  // {project,chains[],runningNodes[],dispatcherSessions[],delegateSessions[],total}
  // 未挂载 → 404 {error}
  projectInflight: (name) => `/api/projects/${encodeURIComponent(name)}/inflight`,
};

/** 链控合法动作（与引擎面三条端点一一对应；禁前端自造第四种）。 */
export const CHAIN_CONTROL_ACTIONS = ['pause', 'resume', 'cancel'];

export const NODE_WS = {
  created: 'nodeCreated',
  updated: 'nodeUpdated',
  completed: 'nodeCompleted',
  removed: 'nodeRemoved',
};

// blocked 已退役（no-blocked-semantics 一期：blocked 终态整体退役，引擎零写点——
// 节点不清 ⇒ AskHost 问信任的 root，不申报停等态）。'blocked' 仅为渲染 legacy 存量行
// 保留（旧盘面已写入的行按原样式展示；新图不会出现该状态）。
export const NODE_STATUS = ['pending', 'running', 'completed', 'failed', 'blocked', 'cancelled', 'wiring'];

// 节点状态 → 面板状态色 class（复用 flow-run 的 solar 状态色，见 flowCss.js；
// blocked 色仅 legacy 存量行命中）
export const NODE_STATUS_CLS = {
  pending: 'pending',
  running: 'running',
  completed: 'completed',
  failed: 'failed',
  blocked: 'blocked',
  cancelled: 'cancelled',
  wiring: 'pending',
};

// ── 数据访问层（真实 REST，契约 §1/§3）───────────────────
/** Project list, wire-verbatim (GET /api/projects, needs auth) — returns the
 *  response text alongside the parsed rows; `raw` is the raw wire payload (not
 *  a local re-serialization).
 *  Retention note (projcreate-redesign batch, 2026-09-24): this function's
 *  original consumer was the Projects panel "source" view (A-wave ②), which the
 *  author's ruling (a) removed entirely. The function is KEPT because
 *  `fetchProjects` — its only live consumer (taskList.js) — still uses it as the
 *  single request point; `fetchProjects` now discards the `raw` field. The
 *  earlier batch's claim that "both sides can never read different payloads" no
 *  longer applies to any UI surface (keeping this function leaves taskList's
 *  fetch leg untouched).
 *  @returns {Promise<{projects: Array<any>, unmounted: Array<any>, raw: string}>} */
let projectsCache = null;
let inFlightProjectsFetch = null;

/** 返回最近一次成功拉取的 /api/projects 快照（SWR 热开用）；无缓存或已失效返回 null。 */
export function getCachedProjectsRaw() {
  return projectsCache;
}

/** 写操作（创建/归档/卸载/重挂/改描述）后主动失效项目列表缓存。 */
export function invalidateProjectsCache() {
  projectsCache = null;
}

export async function fetchProjectsRaw() {
  if (inFlightProjectsFetch) return inFlightProjectsFetch;
  inFlightProjectsFetch = (async () => {
    const r = await fetch(API.projects, { headers: authHeaders() });
    if (!r.ok) {
      if (r.status === 401 || r.status === 403) {
        invalidateProjectsCache();
        noteAuthRejected('projects');
      }
      throw new Error(`projects ${r.status}`);
    }
    const raw = await r.text();
    let data = null;
    try { data = JSON.parse(raw); } catch (_) { data = null; }
    const result = {
      projects: Array.isArray(data?.projects) ? data.projects : [],
      unmounted: Array.isArray(data?.unmounted) ? data.unmounted : [],
      dataRoot: typeof data?.dataRoot === 'string' ? data.dataRoot : '',
      raw,
    };
    projectsCache = result;
    return result;
  })();
  try {
    return await inFlightProjectsFetch;
  } finally {
    inFlightProjectsFetch = null;
  }
}

/** 项目列表。GET /api/projects（需 auth）→ {projects:[...]} */
export async function fetchProjects() {
  const { projects } = await fetchProjectsRaw();
  return projects;
}

export const FLOW_MAP_TIMEOUT_MS = Number(globalThis.__nfFlowMapTimeoutMs) > 0
  ? Number(globalThis.__nfFlowMapTimeoutMs)
  : 12000;

async function isRegisteredProject(projectName) {
  const { projects, unmounted } = getCachedProjectsRaw() || await fetchProjectsRaw();
  return !unmounted.some(p => p.name === projectName) && projects.some(p => p.name === projectName && !p.unmounted && !p.archived && p.mounted !== false);
}

export async function fetchFlowMap(projectName, timeoutMs = FLOW_MAP_TIMEOUT_MS) {
  if (!await isRegisteredProject(projectName)) {
    return { nodes: [], worktrees: [], meta: { project: projectName, updatedAt: Date.now() }, notMounted: true };
  }
  const ctrl = typeof AbortController === 'function' && timeoutMs > 0 ? new AbortController() : null;
  const timer = ctrl ? setTimeout(() => ctrl.abort(), timeoutMs) : 0;
  try {
    const r = await fetch(API.flowMap(projectName), { headers: authHeaders(), signal: ctrl?.signal });
    if (r.status === 404) {
      return { nodes: [], worktrees: [], meta: { project: projectName, updatedAt: Date.now() }, notMounted: true };
    }
    if (!r.ok) throw new Error(`flow-map ${r.status}`);
    return await r.json();
  } finally {
    if (timer) clearTimeout(timer);
  }
}

/** 节点结果全文取用超时（ms，2026-09-11 fmresult 批）。取值理由：结果端点是网关
 *  本地内存读（单节点 results/<id>.md 水合全文），正常往返为毫秒级（实测 <20ms，
 *  见 fmresult-placeholder 批证据）；12s 留足网关在 agent 回合
 *  高峰/归档大批量下的抖动余量，同时把「占位无限挂起」压缩为有界等待——超过即落
 *  明确错误态（原因 + 可操作提示），用户不再面对无终态的「…」。 */
export const NODE_RESULT_TIMEOUT_MS = 12000;
/** 超时标记 message（与 fetch 自身的网络拒绝区分）。 */
const NODE_RESULT_TIMEOUT_MSG = 'nf-result-timeout';

/**
 * 节点结果三态结果对象（见 fetchNodeResultDetail 文档）。
 * @typedef {{state: 'ok', result: string}
 *   | {state: 'empty'}
 *   | {state: 'http', status: number}
 *   | {state: 'network'}
 *   | {state: 'timeout'}} NodeResultOutcome
 */

/** 节点结果全文。GET /api/projects/<name>/flow-map/nodes/<nodeId>/result（需 auth）→ {id,name,status,result}。
 *  20260905 载荷收敛：NodePayload 快照/事件为元数据 only（无 result 键，hasResult 标记），
 *  详情窗打开时经本调用按需取全文。
 *
 *  2026-09-11 fmresult 批：返回值由「全文 | null」升级为**三态结果对象**——旧形态把
 *  「节点无结果（200 + result:null）」与「端点不可达（404/5xx/网络/超时）」压成同一个
 *  null，详情窗只能一律落空态文案 ⇒ 「错误态与空态混淆」且挂死请求让占位「…」永无终态。
 *  状态语义（消费端 = flowMapArchive 结果区终态判定）：
 *    ok      200 且 result 为非空字符串（全文）
 *    empty   200 但 result 非字符串/空白（节点确实没有结果——不是错误）
 *    http    非 2xx（404 = 节点不在活动区/归档区或项目未挂载；5xx = 服务异常）
 *    network fetch 拒绝或响应不可解析（断网/连接被拒/坏响应）
 *    timeout 超时无响应（AbortController 中止，见 NODE_RESULT_TIMEOUT_MS）
 *  调用方按 state 分流：ok → 换装、empty → 空态、其余 → 明确错误态。
 *  @param {string} projectName @param {string} nodeId @param {number=} timeoutMs
 *  @returns {Promise<NodeResultOutcome>} */
export async function fetchNodeResultDetail(projectName, nodeId, timeoutMs = NODE_RESULT_TIMEOUT_MS) {
  const ctrl = typeof AbortController === 'function' ? new AbortController() : null;
  /** @type {any} */
  let timer = 0;
  try {
    /** 超时守（2026-09-11 fmresult 批）：结果端点无响应时旧实现让详情窗占位「…」
     *  无限挂起（用户无任何终态、无重试线索）。本 Promise 到点即 abort 底层请求并
     *  以固定 message 标记超时（与网络拒绝区分）。 */
    const timeout = new Promise((_, rej) => {
      timer = setTimeout(() => {
        rej(new Error(NODE_RESULT_TIMEOUT_MSG)); // 先落超时判定（abort 触发的 AbortError 会先入微任务队列抢跑）
        if (ctrl) ctrl.abort();
      }, timeoutMs);
    });
    const res = await /** @type {Response} */ (await Promise.race([
      fetch(API.nodeResult(projectName, nodeId), ctrl ? { headers: authHeaders(), signal: ctrl.signal } : { headers: authHeaders() }),
      timeout,
    ]));
    if (!res.ok) return { state: 'http', status: res.status };
    const data = await res.json();
    const result = typeof data?.result === 'string' ? data.result : '';
    return result.trim() ? { state: 'ok', result } : { state: 'empty' };
  } catch (e) {
    const err = /** @type {any} */ (e);
    // AbortError 仅由本函数的超时 abort 产生（无其它取消源）⇒ 同样归入 timeout。
    const isTimeout = !!(err && (err.message === NODE_RESULT_TIMEOUT_MSG || err.name === 'AbortError'));
    return { state: isTimeout ? 'timeout' : 'network' };
  } finally {
    if (timer) clearTimeout(timer);
  }
}

/** Flow Archive 分批内容（裁定④「TTL 分开」批）。GET .../flow-map/archive（需 auth）
 *  → batches 数组（显示窗 24h 内，服务端已过滤）。未挂载/异常 → 返回 null（调用方
 *  静默保留既有派生数据，下触发重试）。 */
export async function fetchFlowMapArchive(projectName) {
  try {
    if (!await isRegisteredProject(projectName)) return null;
    const r = await fetch(API.flowMapArchive(projectName), { headers: authHeaders() });
    if (!r.ok) return null;
    const data = await r.json();
    return Array.isArray(data?.batches) ? data.batches : null;
  } catch (_) {
    return null;
  }
}

/**
 * 链控三动作（pause / resume / cancel）统一取数点。POST /api/projects/<name>/chains/<chainId>/<action>
 * （需 auth）。返回可判别结果对象——调用方据此分流（成功刷新 / 拒绝提示 / 网络错误），
 * 不抛异常（面板腿不因单次链控失败而中断）。
 *
 * 契约（引擎面 `ProjectsRoutes.chainControlRoute`）：
 *   ok   200 —— data = {chainId,title,status,memberIds,pausedAt,cancelledAt}|{chainId,status,...}
 *   http 非 2xx —— status + data.error（404 携带 CHAIN_NOT_FOUND / CHAIN_SINGLE_MEMBER /
 *        CHAIN_CANCELLED 码前缀与可行动说明）
 *   network fetch 拒绝或响应不可解析
 * @param {string} projectName @param {string} chainId
 * @param {'pause'|'resume'|'cancel'} action
 * @returns {Promise<{state:'ok', data:any}|{state:'http', status:number, data:any}|{state:'network'}>}
 */
export async function controlChain(projectName, chainId, action) {
  if (!CHAIN_CONTROL_ACTIONS.includes(action)) return { state: 'network' };
  try {
    const r = await fetch(API.chainControl(projectName, chainId, action), {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
    });
    let data = null;
    try { data = await r.json(); } catch (_) { data = null; }
    if (!r.ok) return { state: 'http', status: r.status, data };
    invalidateProjectsCache();
    return { state: 'ok', data };
  } catch (_) {
    return { state: 'network' };
  }
}

/**
 * 项目描述写穿（台账 #920 2026-10-27）。POST /api/projects/<name>/description，
 * body {description}（空串 = 清空）。三态结果对象（与 fetchNodeResultDetail 同族）：
 *   ok      200（data.saved === true；幂等腿 data.unchanged === true，零写入不发帧）
 *   http    非 2xx（404 = 项目不存在 / 名字非法；401/403 走 sessionGate 同族上报）
 *   network fetch 拒绝
 * @param {string} projectName @param {string} description
 */
export async function updateProjectDescription(projectName, description) {
  try {
    const r = await fetch(API.projectDescription(projectName), {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ description: String(description ?? '') }),
    });
    if (r.status === 401 || r.status === 403) noteAuthRejected('projects');
    let data = null;
    try { data = await r.json(); } catch (_) { data = null; }
    if (!r.ok) return { state: 'http', status: r.status, data };
    invalidateProjectsCache();
    return { state: 'ok', data };
  } catch (_) {
    return { state: 'network' };
  }
}

/**
 * 项目硬卸载（unmount-console 面板批 2026-11-02）。POST /api/projects/<name>/unmount
 * （零 body；引擎单点 = ProjectUnmount，先停飞后摘面，零工作区删除）。三态结果对象
 * （与 updateProjectDescription 同族）：
 *   ok      200（data.project / data.unmountedAt / data.alreadyUnmounted…）
 *   http    非 2xx（404 = 不存在/未挂载/排空超时中止——挂载面零触碰，重试安全）
 *   network fetch 拒绝
 * @param {string} projectName
 */
export async function unmountProject(projectName) {
  try {
    const r = await fetch(API.projectUnmount(projectName), {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: '{}',
    });
    if (r.status === 401 || r.status === 403) noteAuthRejected('projects');
    let data = null;
    try { data = await r.json(); } catch (_) { data = null; }
    if (!r.ok) return { state: 'http', status: r.status, data };
    invalidateProjectsCache();
    return { state: 'ok', data };
  } catch (_) {
    return { state: 'network' };
  }
}

/**
 * 卸载态项目恢复挂载（unmount-console 面板批 2026-11-02）。POST
 * /api/projects/<name>/remount（零 body；引擎单点 = ProjectRemount：校验盘面定义→
 * 摘卸载标记→挂载）。三态结果对象同族：
 *   ok      200（data.project / data.remountedAt / data.alreadyMounted）
 *   http    非 2xx（404 = 不存在/已归档/挂载失败——卸载态保持，重试安全）
 *   network fetch 拒绝
 * @param {string} projectName
 */
export async function remountProject(projectName) {
  try {
    const r = await fetch(API.projectRemount(projectName), {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: '{}',
    });
    if (r.status === 401 || r.status === 403) noteAuthRejected('projects');
    let data = null;
    try { data = await r.json(); } catch (_) { data = null; }
    if (!r.ok) return { state: 'http', status: r.status, data };
    invalidateProjectsCache();
    return { state: 'ok', data };
  } catch (_) {
    return { state: 'network' };
  }
}

/**
 * 在飞工作计数（unmount-console 面板批 2026-11-02）。GET
 * /api/projects/<name>/inflight → {chains[],runningNodes[],dispatcherSessions[],
 * delegateSessions[],total}（确认卡「如实展示在飞工作」的数据源；只读零副作用）。
 * 三态结果对象同族；404 = 项目未挂载/不存在。
 * @param {string} projectName
 */
export async function fetchProjectInflight(projectName) {
  try {
    const r = await fetch(API.projectInflight(projectName), { headers: authHeaders() });
    if (r.status === 401 || r.status === 403) noteAuthRejected('projects');
    let data = null;
    try { data = await r.json(); } catch (_) { data = null; }
    if (!r.ok) return { state: 'http', status: r.status, data };
    invalidateProjectsCache();
    return { state: 'ok', data };
  } catch (_) {
    return { state: 'network' };
  }
}

/** 从 NodeList 汇总项目简要状态（「当前后台运行 agent 数」+「简要状态」）。 */
export function summarize(fm) {
  const nodes = fm?.nodes || [];
  const running = nodes.filter((n) => n.status === 'running').length;
  const failed = nodes.filter((n) => n.status === 'failed').length;
  const pending = nodes.filter((n) => n.status === 'pending').length;
  const completed = nodes.filter((n) => n.status === 'completed').length;
  let brief;
  if (running > 0) brief = `${running} 节点运行中`;
  else if (failed > 0) brief = `${failed} 节点失败`;
  else if (pending > 0) brief = `${pending} 节点等待`;
  else if (nodes.length === 0) brief = '空闲';
  else brief = `${completed} 节点已完成`;
  // total：完整节点数（含已归档终态节点）——项目面板据此判断「有节点才可点进 Flow Map」。
  return { total: nodes.length, running, failed, pending, completed, brief, notMounted: !!fm?.notMounted };
}

// ── AGENTS.md 读取/保存（契约 §1：GET / PUT /api/projects/<name>/agent.md）──

/** 读取项目 AGENTS.md。GET → {content}；404（项目不存在/无 AGENTS.md）返回缺省文本。 */
export async function fetchAgentFile(name) {
  const r = await fetch(API.agentFile(name), { headers: authHeaders() });
  if (r.status === 404) return '# AGENTS.md\n\n（暂无内容）\n';
  if (!r.ok) throw new Error(`agent.md ${r.status}`);
  const data = await r.json();
  return data?.content ?? '';
}

/** 保存项目 AGENTS.md。PUT body {content} → {saved:true}（写回工作区根 AGENTS.md）。 */
export async function saveAgentFile(name, content) {
  const r = await fetch(API.agentFile(name), {
    method: 'PUT',
    headers: { ...authHeaders(), 'Content-Type': 'application/json' },
    body: JSON.stringify({ content }),
  });
  if (!r.ok) throw new Error(`agent.md save ${r.status}`);
  return { ok: true };
}

export async function fetchBranchMergeStatus(name) {
  const response = await fetch(`/api/projects/${encodeURIComponent(name)}/branch-merges`, { headers: authHeaders() });
  const data = await response.json();
  if (!response.ok) throw new Error(data.error || `branch merges ${response.status}`);
  return data;
}

export async function requestBranchMerge(name, taskId, worktreeId, options = {}) {
  const response = await fetch(`/api/projects/${encodeURIComponent(name)}/branch-merges`, {
    method: 'POST', headers: { ...authHeaders(), 'Content-Type': 'application/json' },
    body: JSON.stringify({ taskId, worktreeId, ...options }),
  });
  const data = await response.json();
  if (!response.ok) throw new Error(data.error || data.detail || `branch merge ${response.status}`);
  return data;
}

export async function fetchProjectWorkspaces(name) {
  const response = await fetch(`/api/projects/${encodeURIComponent(name)}/workspaces`, { headers: authHeaders() });
  const data = await response.json();
  if (!response.ok) throw new Error(data.error || `workspaces ${response.status}`);
  return data;
}

// ── Git 可视化只读数据面（gitviz-mvp 批 2026-11-19）──────────────────────────
/** 拉一次只读 git 图（泳道 + 提交 + 热力图）。三态结果对象同族（ok / http / network）：
 *   · ok      → 后端载荷（state:'ok' 或 'not-a-repo'，两者都是 200 的正常读数）
 *   · http    → 非 2xx（404 = 项目不存在/未挂载；401/403 走 sessionGate 同族上报）
 *   · network → fetch 拒绝
 *  本函数零写请求（GET 单一）。
 *  @param {string} projectName
 *  @param {{limit?:number, lanes?:number, heatDays?:number}} [opts]
 *  @returns {Promise<{state:'ok', data:any}|{state:'http', status:number, data:any}|{state:'network'}>} */
export async function fetchGitGraphResult(projectName, opts) {
  try {
    const r = await fetch(API.gitGraph(projectName, opts), { headers: authHeaders() });
    if (r.status === 401 || r.status === 403) noteAuthRejected('git-graph');
    let data = null;
    try { data = await r.json(); } catch (_) { data = null; }
    if (!r.ok) return { state: 'http', status: r.status, data };
    invalidateProjectsCache();
    return { state: 'ok', data };
  } catch (_) {
    return { state: 'network' };
  }
}

/** 便捷形态：直接返回载荷本体（失败时抛出，供视图的错误态消费）。 */
export async function fetchGitGraph(projectName, opts) {
  const res = await fetchGitGraphResult(projectName, opts);
  if (res.state === 'ok') return res.data;
  if (res.state === 'http') throw new Error(`git-graph ${res.status}${res.data?.error ? `: ${res.data.error}` : ''}`);
  throw new Error('git-graph 网络不可达');
}

/** 拉取项目变更申请队列（P4 真实后端投影）。
 *  @param {string} projectName
 *  @param {string} [target]
 *  @returns {Promise<{protocolVersion:number, baselineRef?:string, changes:any[]}>} */
export async function fetchProjectChanges(projectName, target) {
  const r = await fetch(API.projectChanges(projectName, target), { headers: authHeaders() });
  if (r.status === 401 || r.status === 403) noteAuthRejected('changes');
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || `changes ${r.status}`);
  return data;
}

/** 拉取托管工作树回收预演计划（只读 dry-run）。
 *  @param {string} projectName
 *  @returns {Promise<any>} */
export async function fetchProjectCleanupPlan(projectName) {
  const r = await fetch(API.projectCleanupPlan(projectName), { headers: authHeaders() });
  if (r.status === 401 || r.status === 403) noteAuthRejected('cleanup-plan');
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || `cleanup-plan ${r.status}`);
  return data;
}

/** 触发变更申请动作（approve / cancel 等；服务端鉴权）。
 *  @param {string} projectName
 *  @param {string} changeId
 *  @param {string} action
 *  @param {Record<string, any>} [body]
 *  @returns {Promise<any>} */
export async function postProjectChangeAction(projectName, changeId, action, body) {
  const r = await fetch(API.projectChangeAction(projectName, changeId, action), {
    method: 'POST',
    headers: { ...authHeaders(), 'Content-Type': 'application/json' },
    body: JSON.stringify(body || {})
  });
  if (r.status === 401) noteAuthRejected(`change-${action}`);
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.reason || data.error || `change ${action} ${r.status}`);
  return data;
}
