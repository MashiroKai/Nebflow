// changeQueuePanel.js — Stand 项目交付统一挂载模块（单一队列视图 + 共用申请对象 + 真实后端端点）
import {
  fetchProjectChanges,
  fetchProjectCleanupPlan,
  postProjectChangeAction,
} from './nodeData.js';

const STEPS = [
  {
    num: '01 / WORKTREE',
    shortName: '任务独立工作区',
    title: '01 · 任务独立工作区',
    body: '每个普通任务在 Stand 托管的独立临时工作树（worktree）中执行，隔离主仓工作区与未提交改动，避免并发任务互相污染。',
  },
  {
    num: '02 / GATE',
    shortName: '候选验收',
    title: '02 · 候选验收（门禁）',
    body: '基于目标基线 B 与任务源 S 合成候选 M，运行行为测试与设计场景核验。仅当「新增失败 = 0」时允许进入下一阶段；出现新增失败则候选 M 不落地，保留任务树与本轮证据。',
  },
  {
    num: '03 / INTEGRATE',
    shortName: '本地集成',
    title: '03 · 本地集成（不推送）',
    body: '普通任务自动合入本地 feat/base，不执行 git push。若目标分支为 main 或 release/*，则即使验收全绿也会暂停，等待人工批准后再推进本地 ref。',
  },
  {
    num: '04 / CLEANUP',
    shortName: '托管树回收',
    title: '04 · 仅回收托管临时树',
    body: '仅在候选成功落地后，安全清理 Stand 托管的临时工作树；未落地的失败任务或外部手工创建的目录一律不回收，并写入审计记录。',
  },
];

const STORE_SYM = Symbol.for('stand.deliveryStore');

function getStore(pane) {
  return pane ? (pane[STORE_SYM] || null) : null;
}

function setStore(pane, store) {
  if (pane) pane[STORE_SYM] = store;
}

/**
 * @param {string} tag
 * @param {Record<string, any>} [attrs]
 * @param {...(Node|string|null|undefined|false)} children
 * @returns {HTMLElement}
 */
function el(tag, attrs, ...children) {
  const node = document.createElement(tag);
  if (attrs) {
    for (const [k, v] of Object.entries(attrs)) {
      if (v == null || v === false) continue;
      if (k === 'className') node.className = String(v);
      else if (k === 'textContent') node.textContent = String(v);
      else if (k.startsWith('on') && typeof v === 'function') {
        node.addEventListener(k.slice(2).toLowerCase(), v);
      } else if (k === 'disabled') {
        /** @type {HTMLButtonElement} */ (node).disabled = Boolean(v);
      } else if (k === 'hidden') {
        node.hidden = Boolean(v);
      } else {
        node.setAttribute(k, v === true ? '' : String(v));
      }
    }
  }
  for (const ch of children) {
    if (ch == null || ch === false) continue;
    if (typeof ch === 'string' || typeof ch === 'number') {
      node.appendChild(document.createTextNode(String(ch)));
    } else if (Array.isArray(ch)) {
      for (const item of ch) {
        if (item != null && item !== false) {
          node.appendChild(typeof item === 'string' ? document.createTextNode(item) : item);
        }
      }
    } else {
      node.appendChild(ch);
    }
  }
  return node;
}

/** @param {string} ref */
function shortRef(ref) {
  return String(ref || '').replace(/^refs\/heads\//, '') || 'feat/base';
}

/** @param {string} sha */
function shortSha(sha) {
  const s = String(sha || '').trim();
  return s.length > 7 ? s.slice(0, 7) : (s || '—');
}

/** @param {string} status */
function uiBucket(status) {
  if (status === 'blocked' || status === 'needs_revision') return 'blocked';
  if (status === 'awaiting_approval') return 'pending';
  if (status === 'landed') return 'landed';
  if (status === 'cancelled' || status === 'superseded') return 'cancelled';
  return 'pending';
}

/** @param {any} c */
function statusLabel(c) {
  switch (c.status) {
    case 'blocked':
    case 'needs_revision':
      return '检查未通过 · 未落地';
    case 'awaiting_approval':
      return '验收全绿 · 等待批准';
    case 'landed':
      return '已本地集成 · 已记录';
    case 'queued':
      return '排队中';
    case 'validating':
      return '候选验收中';
    case 'ready':
      return '待落地';
    case 'landing':
      return '落地中';
    case 'cancelled':
      return '已取消';
    case 'superseded':
      return '已被替代';
    default:
      return String(c.status || '未知');
  }
}

/** @param {any} c */
function statusBadgeClass(c) {
  const b = uiBucket(c.status);
  if (b === 'blocked') return 'cq-badge cq-badge-danger';
  if (b === 'pending') return 'cq-badge cq-badge-warn';
  if (b === 'landed') return 'cq-badge cq-badge-ok';
  return 'cq-badge cq-badge-neutral';
}

/**
 * Returns the single shared delivery store bound to `pane` (if mounted).
 * @param {HTMLElement | null} pane
 */
export function getDeliveryState(pane) {
  return getStore(pane);
}

/**
 * Resolves the single active change/application object from the shared store.
 * @param {any} store
 */
export function getSelectedChange(store) {
  if (!store || !Array.isArray(store.changes) || store.changes.length === 0) return null;
  return store.changes.find((item) => item.changeId === store.selectedId) || store.changes[0] || null;
}

/**
 * Renders the Candidate (B + S -> M), 3-tab Evidence Chain, and Audit/Actions cards
 * from a single shared `store` and change object. Used by both Git 面板 and gitVizView.
 * @param {HTMLElement} container
 * @param {any} store
 * @param {{onSelectCandidate?: (id: string) => void, onSelectEvidenceTab?: (tab: 'scenario'|'test'|'run') => void, onAction?: (action: string, change: any) => void}} handlers
 */
export function renderCandidateEvidenceCards(container, store, handlers = {}) {
  const c = getSelectedChange(store);
  if (!c) {
    container.appendChild(el('div', { className: 'cq-card' },
      el('div', { className: 'cq-card-title', textContent: '暂无变更申请' }),
      el('div', { className: 'cq-muted', textContent: '当任务通过提交接口入队后，可在此查看 B + S → M 候选与证据链。' })
    ));
    return;
  }

  // Candidate Switcher
  const switcher = el('div', { className: 'cq-cand-switcher', 'aria-label': '切换候选' },
    ...store.changes.map((item) => {
      const b = uiBucket(item.status);
      const badgeText = b === 'blocked'
        ? `失败 ${Array.isArray(item.newFailures) ? item.newFailures.length : 1}`
        : (b === 'pending' ? '待批' : '已落');
      return el('button', {
        type: 'button',
        className: `cq-cand-pill${item.changeId === c.changeId ? ' active' : ''}`,
        'data-cand-id': item.changeId,
        onClick: () => handlers.onSelectCandidate && handlers.onSelectCandidate(item.changeId),
      },
      el('span', { className: 'cq-mono', textContent: item.changeId }),
      el('span', { className: 'cq-muted', textContent: shortRef(item.targetRef) }),
      el('span', { className: statusBadgeClass(item), textContent: badgeText })
      );
    })
  );
  container.appendChild(switcher);

  // B + S -> M Card
  const b = uiBucket(c.status);
  const candBoxClass = b === 'blocked' ? 'cand-blocked' : (b === 'pending' ? 'cand-pending' : 'cand-landed');
  const candLabel = b === 'blocked'
    ? '候选 M（未落地 · ref 未推进）'
    : (b === 'pending'
      ? `候选 M（门禁通过 · 等批准 @ ${shortSha(c.candidateSha || c.sourceSha)}）`
      : `候选 M（已本地集成 @ ${shortSha(c.candidateSha || c.sourceSha)}）`);
  const failCount = Array.isArray(c.newFailures) ? c.newFailures.length : 0;

  container.appendChild(el('section', { className: 'cq-card', id: 'cq-git-candidate-card', 'data-selected-change-id': c.changeId },
    el('div', { className: 'cq-card-head' },
      el('div', { className: 'cq-card-title' },
        el('span', { className: 'cq-mono', textContent: shortRef(c.targetRef) }),
        el('span', { className: 'cq-muted', textContent: '/' }),
        el('span', { className: 'cq-mono', textContent: c.changeId }),
        el('span', { textContent: c.title || c.specId || c.changeId })
      ),
      el('span', { className: statusBadgeClass(c), textContent: statusLabel(c) })
    ),
    el('div', { className: 'cq-merge-flow' },
      el('div', { className: 'cq-node-box' },
        el('div', { className: 'cq-node-tag', textContent: '基线 B' }),
        el('div', { className: 'cq-node-ref', textContent: `${shortRef(c.targetRef)} @ ${shortSha(c.baseSha)}` }),
        el('div', { className: 'cq-node-sub', textContent: '当前本地目标分支' })
      ),
      el('div', { className: 'cq-merge-op', textContent: '＋' }),
      el('div', { className: 'cq-node-box' },
        el('div', { className: 'cq-node-tag', textContent: '源 S' }),
        el('div', { className: 'cq-node-ref', textContent: c.sourceBranch || '—' }),
        el('div', { className: 'cq-node-sub', textContent: `tip ${shortSha(c.sourceSha)} · rev ${c.revision}` })
      ),
      el('div', { className: 'cq-merge-op', textContent: '→' }),
      el('div', { className: `cq-node-box ${candBoxClass}` },
        el('div', { className: 'cq-node-tag', textContent: '候选 M' }),
        el('div', { className: 'cq-node-ref', textContent: candLabel }),
        el('div', { className: 'cq-node-sub', textContent: `新增失败：${failCount} · 远端不推送` })
      )
    )
  ));

  // Evidence chain card (3 tabs)
  const constraints = Array.isArray(c.constraints) ? c.constraints : [];
  const evContent = (() => {
    if (store.evidenceTab === 'scenario') {
      const specLine = constraints.map((ct) => `${ct.specId} (${ct.assertionId})`).join('\n') || (c.specId || '无约束声明');
      return {
        title: `设计场景 · ${c.specId || 'OpenSpec'}`,
        summary: 'OpenSpec 场景与可执行约束声明，面板请求严禁绕过门禁直接推进 ref。',
        code: `Spec: ${specLine}\nTarget: ${shortRef(c.targetRef)}\nGateMode: ${c.gateMode || 'strict'}`,
      };
    }
    if (store.evidenceTab === 'test') {
      const selectors = constraints.map((ct) => `${ct.assertionId} -> ${ct.testSelector}`).join('\n') || '未绑定测试选择器';
      return {
        title: `行为测试 · ${constraints.length} 项断言`,
        summary: '验证目标分支指针在门禁未通过时保持不变，新增失败必须为 0。',
        code: selectors,
      };
    }
    const conflicts = Array.isArray(c.conflictFiles) && c.conflictFiles.length > 0
      ? `\nConflict files: ${c.conflictFiles.join(', ')}`
      : '';
    const failures = failCount > 0 ? `\nNew failures: ${c.newFailures.join(', ')}` : '';
    return {
      title: `本轮证据 · Round #${c.roundNumber ?? c.revision}`,
      summary: c.detail || c.reasonCode,
      code: `Status: ${c.status} (${c.reasonCode})\nBase B: ${c.baseSha || '—'}\nCandidate M: ${c.candidateSha || '—'}${failures}${conflicts}`,
    };
  })();

  container.appendChild(el('section', { className: 'cq-card', id: 'cq-git-evidence-card' },
    el('div', { className: 'cq-card-head' },
      el('div', { className: 'cq-card-title' },
        b === 'blocked' ? `新增失败 · ${failCount}` : '门禁验收结果',
        el('span', {
          className: `cq-badge ${failCount > 0 || b === 'blocked' ? 'cq-badge-danger' : 'cq-badge-ok'}`,
          textContent: c.specId || c.reasonCode,
        })
      ),
      el('span', { className: 'cq-muted', textContent: '设计场景 ↔ 行为测试 ↔ 本轮证据' })
    ),
    el('div', { className: 'cq-ev-tabs', role: 'tablist', 'aria-label': '证据链阶段' },
      el('button', {
        type: 'button',
        className: `cq-ev-tab${store.evidenceTab === 'scenario' ? ' active' : ''}`,
        'data-ev-tab': 'scenario',
        textContent: '1. 设计场景',
        onClick: () => handlers.onSelectEvidenceTab && handlers.onSelectEvidenceTab('scenario'),
      }),
      el('button', {
        type: 'button',
        className: `cq-ev-tab${store.evidenceTab === 'test' ? ' active' : ''}`,
        'data-ev-tab': 'test',
        textContent: '2. 行为测试',
        onClick: () => handlers.onSelectEvidenceTab && handlers.onSelectEvidenceTab('test'),
      }),
      el('button', {
        type: 'button',
        className: `cq-ev-tab${store.evidenceTab === 'run' ? ' active' : ''}`,
        'data-ev-tab': 'run',
        textContent: '3. 本轮证据',
        onClick: () => handlers.onSelectEvidenceTab && handlers.onSelectEvidenceTab('run'),
      })
    ),
    el('div', { className: 'cq-ev-panel' },
      el('div', { textContent: evContent.title }),
      el('div', { className: 'cq-muted', textContent: evContent.summary }),
      el('pre', { className: 'cq-code-block', textContent: evContent.code })
    )
  ));

  // Audit & recycle card with server-driven allowedActions + disabledActions
  const allowed = Array.isArray(c.allowedActions) ? c.allowedActions : [];
  const disabledMap = (c.disabledActions && typeof c.disabledActions === 'object') ? c.disabledActions : {};
  const bypassAllowed = allowed.includes('bypass_gate');
  const bypassReason = String(disabledMap.bypass_gate || c.reasonCode || '');
  const canApprove = allowed.includes('approve');
  const approveReason = String(disabledMap.approve || '');
  const canCancel = allowed.includes('cancel');
  const cancelReason = String(disabledMap.cancel || '');

  const cleanupMatch = Array.isArray(store.cleanupPlan?.items)
    ? store.cleanupPlan.items.find((it) => it.worktreeId === c.worktreeId)
    : null;
  const worktreeDesc = cleanupMatch
    ? `${cleanupMatch.worktreePath}（${cleanupMatch.reasonCode}：${cleanupMatch.detail}）`
    : (c.worktreePath || c.worktreeId || '—');

  const actionControls = el('div', { className: 'cq-filters' });
  if (canApprove || approveReason) {
    actionControls.appendChild(el('button', {
      type: 'button',
      className: 'cq-btn cq-btn-primary',
      'data-cq-action': 'approve',
      disabled: store.busyAction || !canApprove,
      title: !canApprove ? approveReason : '',
      textContent: !canApprove && approveReason
        ? `批准本地集成（${approveReason}）`
        : `批准本地集成 ${shortRef(c.targetRef)}`,
      onClick: () => canApprove && handlers.onAction && handlers.onAction('approve', c),
    }));
  }
  if (canCancel || cancelReason) {
    actionControls.appendChild(el('button', {
      type: 'button',
      className: 'cq-btn',
      'data-cq-action': 'cancel',
      disabled: store.busyAction || !canCancel,
      title: !canCancel ? cancelReason : '',
      textContent: !canCancel && cancelReason ? `取消申请（${cancelReason}）` : '取消申请',
      onClick: () => canCancel && handlers.onAction && handlers.onAction('cancel', c),
    }));
  }
  if (b === 'blocked' || !bypassAllowed) {
    actionControls.appendChild(el('button', {
      type: 'button',
      className: 'cq-btn cq-btn-danger-outline',
      'data-cq-action': 'bypass_gate',
      disabled: !bypassAllowed,
      title: bypassReason,
      textContent: bypassReason ? `绕过测试强制落地（${bypassReason}）` : '绕过测试强制落地',
    }));
  }

  container.appendChild(el('section', { className: 'cq-card', id: 'cq-git-audit-card' },
    el('div', { className: 'cq-card-head' },
      el('div', { className: 'cq-card-title', textContent: '回收与审计' }),
      el('span', { className: 'cq-mono cq-muted', textContent: c.auditId || c.changeId })
    ),
    el('div', { className: 'cq-kv-list' },
      el('div', { className: 'cq-kv-k', textContent: '工作树状态' }),
      el('div', { textContent: worktreeDesc }),
      el('div', { className: 'cq-kv-k', textContent: '原任务地址' }),
      el('div', { className: 'cq-mono', textContent: c.taskId ? `task://${store.projectName}/${c.taskId}` : '—' }),
      el('div', { className: 'cq-kv-k', textContent: '回收策略' }),
      el('div', { textContent: c.cleanupStatus ? `回收任务状态：${c.cleanupStatus}` : (c.detail || '仅回收已落地的托管临时树') })
    ),
    el('div', { className: 'cq-guard-box' },
      el('div', null,
        el('strong', { textContent: '服务端动作边界（allowedActions）' }),
        el('div', { className: 'cq-muted', textContent: `允许动作：${allowed.length ? allowed.join(', ') : '无（只读归档）'}` })
      ),
      actionControls
    ),
    store.notice ? el('div', { className: 'cq-inline-notice', textContent: store.notice }) : null
  ));
}

/**
 * Single unified mount entry for the Projects delivery panel (top-level KPI strip +
 * rule chips + single queue view + shared Git panel).
 * @param {HTMLElement} pane
 * @param {{host?: HTMLElement, projectName?: string, projectNames?: string[], initialTab?: 'project'|'git', initialChangeId?: string}} [opts]
 */
export function mountProjectDeliveryPanel(pane, opts = {}) {
  if (!pane) return null;
  let store = getStore(pane);
  if (!store) {
    store = {
      pane,
      host: opts.host || null,
      projectName: opts.projectName || '',
      projectNames: Array.isArray(opts.projectNames) ? opts.projectNames.slice() : [],
      tab: opts.initialTab === 'git' ? 'git' : 'project',
      filter: 'all',
      stepIdx: 0,
      rehearseOpen: true,
      evidenceTab: 'scenario',
      selectedId: opts.initialChangeId || '',
      baselineRef: 'refs/heads/feat/base',
      changes: [],
      cleanupPlan: null,
      loading: false,
      error: '',
      notice: '',
      busyAction: false,
      loadSeq: 0,
      loadData: async () => {},
      render: () => {},
      switchTab: () => {},
      openCandidate: () => {},
      selectProject: () => {},
    };
    setStore(pane, store);
  } else {
    if (opts.host) store.host = opts.host;
    if (opts.initialTab === 'git' || opts.initialTab === 'project') store.tab = opts.initialTab;
    if (opts.initialChangeId) store.selectedId = opts.initialChangeId;
    if (Array.isArray(opts.projectNames)) store.projectNames = opts.projectNames.slice();
    if (opts.projectName && opts.projectName !== store.projectName) {
      store.projectName = opts.projectName;
      store.selectedId = opts.initialChangeId || '';
    }
  }

  const host = store.host || pane;
  let root = /** @type {HTMLElement | null} */ (host.querySelector('.cq-view'));
  if (!root) {
    root = el('div', { className: 'cq-view' });
    host.textContent = '';
    host.appendChild(root);
  }

  async function loadData() {
    if (!store.projectName) {
      store.loading = false;
      store.changes = [];
      store.cleanupPlan = null;
      store.error = '';
      render();
      return;
    }
    const seq = ++store.loadSeq;
    const targetProject = store.projectName;
    store.loading = true;
    store.error = '';
    render();
    try {
      const [chgData, planData] = await Promise.all([
        fetchProjectChanges(targetProject),
        fetchProjectCleanupPlan(targetProject).catch(() => null),
      ]);
      if (seq !== store.loadSeq || targetProject !== store.projectName) return;
      store.baselineRef = chgData?.baselineRef || 'refs/heads/feat/base';
      store.changes = Array.isArray(chgData?.changes) ? chgData.changes : [];
      store.cleanupPlan = planData;
      if (!store.selectedId || !store.changes.some((c) => c.changeId === store.selectedId)) {
        const firstBlocked = store.changes.find((c) => uiBucket(c.status) === 'blocked');
        store.selectedId = (firstBlocked || store.changes[0])?.changeId || '';
      }
    } catch (err) {
      if (seq !== store.loadSeq) return;
      store.error = err instanceof Error ? err.message : String(err);
    } finally {
      if (seq === store.loadSeq) {
        store.loading = false;
        render();
      }
    }
  }

  /** @param {'project'|'git'} nextTab */
  function switchTab(nextTab) {
    store.tab = nextTab;
    render();
  }

  /** @param {string} id */
  function openCandidate(id) {
    store.selectedId = id;
    store.notice = '';
    switchTab('git');
  }

  /** @param {string} name */
  function selectProject(name) {
    if (!name || name === store.projectName) return;
    store.projectName = name;
    store.selectedId = '';
    store.notice = '';
    loadData();
  }

  /** @param {string} action @param {any} change */
  async function runAction(action, change) {
    if (store.busyAction || !store.projectName) return;
    store.busyAction = true;
    store.notice = '';
    render();
    try {
      const body = action === 'approve'
        ? { candidateSha: change.candidateSha || change.sourceSha, policyVersion: change.policyVersion || 1 }
        : {};
      await postProjectChangeAction(store.projectName, change.changeId, action, body);
      await loadData();
      store.busyAction = false;
      store.notice = `已提交 ${action} 请求（${change.changeId}），已同步服务端最新状态。`;
      render();
    } catch (err) {
      store.notice = `操作失败：${err instanceof Error ? err.message : String(err)}`;
      store.busyAction = false;
      render();
    } finally {
      store.busyAction = false;
    }
  }

  function renderProjectPanel(blockedList, pendingList, landedList) {
    const main = el('main', { id: 'cq-panel-project' });

    const activeStep = STEPS[store.stepIdx] || STEPS[0];
    const policyCard = el('section', { className: 'cq-card' },
      el('div', { className: 'cq-card-head' },
        el('div', { className: 'cq-card-title', textContent: '默认交付策略' }),
        el('button', {
          type: 'button',
          className: 'cq-btn',
          id: 'cq-btn-toggle-rehearse',
          textContent: store.rehearseOpen ? '收起规则预演' : '预演这条规则',
          onClick: () => {
            store.rehearseOpen = !store.rehearseOpen;
            render();
          },
        })
      ),
      el('div', { className: 'cq-rule-chips' },
        el('span', { className: 'cq-chip' }, '普通任务 → ', el('strong', { className: 'cq-mono', textContent: shortRef(store.baselineRef) })),
        el('span', { className: 'cq-chip' }, '门禁条件：', el('strong', { textContent: '无新增失败' })),
        el('span', { className: 'cq-chip' }, '清理边界：', el('strong', { textContent: '仅回收托管临时树' })),
        el('span', { className: 'cq-chip' }, '远端边界：', el('strong', { textContent: '本地集成，不自动推送' })),
        el('span', { className: 'cq-chip' }, el('strong', { className: 'cq-mono', textContent: 'main / release' }), ' 需人工批准')
      ),
      store.rehearseOpen ? el('div', { id: 'cq-rehearse-box' },
        el('div', { className: 'cq-muted', textContent: '点击任一阶段预演这条规则的执行动作与失败边界：' }),
        el('div', { className: 'cq-stepper', role: 'tablist', 'aria-label': '规则预演步骤' },
          ...STEPS.map((s, idx) => el('button', {
            type: 'button',
            className: `cq-step${store.stepIdx === idx ? ' active' : ''}`,
            'data-step': String(idx),
            onClick: () => {
              store.stepIdx = idx;
              render();
            },
          },
          el('div', { className: 'cq-step-num', textContent: s.num }),
          el('div', { className: 'cq-step-name', textContent: s.shortName })
          ))
        ),
        el('div', { className: 'cq-step-detail', id: 'cq-step-detail' },
          el('strong', { textContent: activeStep.title }),
          el('div', { textContent: activeStep.body })
        )
      ) : null
    );
    main.appendChild(policyCard);

    // Single unified queue view
    const filtered = store.changes.filter((c) => store.filter === 'all' || uiBucket(c.status) === store.filter);
    const filterButtons = [
      { key: 'all', label: `全部 (${store.changes.length})` },
      { key: 'blocked', label: `需要处理 (${blockedList.length})` },
      { key: 'pending', label: `待批准 (${pendingList.length})` },
      { key: 'landed', label: `已落地 (${landedList.length})` },
    ];
    const queueCard = el('section', { className: 'cq-card' },
      el('div', { className: 'cq-card-head' },
        el('div', { className: 'cq-card-title' },
          '交付队列',
          blockedList.length > 0
            ? el('span', { className: 'cq-badge cq-badge-danger', textContent: `需要处理 · ${blockedList.length}` })
            : null
        ),
        el('div', { className: 'cq-filters', role: 'group', 'aria-label': '队列筛选' },
          ...filterButtons.map((fb) => el('button', {
            type: 'button',
            className: `cq-filter-btn${store.filter === fb.key ? ' active' : ''}`,
            'data-filter': fb.key,
            textContent: fb.label,
            onClick: () => {
              store.filter = fb.key;
              render();
            },
          }))
        )
      ),
      store.loading && store.changes.length === 0
        ? el('div', { className: 'cq-muted', textContent: '正在加载真实变更队列…' })
        : (filtered.length === 0
          ? el('div', { className: 'cq-muted', textContent: store.projectName ? '当前筛选下暂无条目。' : '请先挂载或选择一个项目以查看交付队列。' })
          : el('div', { id: 'cq-queue-list' },
            ...filtered.map((c) => {
              const b = uiBucket(c.status);
              const failCount = Array.isArray(c.newFailures) ? c.newFailures.length : 0;
              const btnLabel = b === 'blocked'
                ? '查看候选与失败证据'
                : (b === 'pending' ? '查看审批候选' : '查看审计记录');
              return el('div', { className: `cq-queue-item is-${b}`, 'data-change-id': c.changeId },
                el('div', { className: 'cq-q-main' },
                  el('div', { className: 'cq-q-head' },
                    el('span', { className: 'cq-mono', textContent: c.changeId }),
                    el('span', { textContent: c.title || c.specId || c.changeId }),
                    el('span', { className: statusBadgeClass(c), textContent: statusLabel(c) })
                  ),
                  el('div', { className: 'cq-q-meta' },
                    el('span', null, '目标：', el('strong', { className: 'cq-mono', textContent: shortRef(c.targetRef) })),
                    el('span', null, '源：', el('span', { className: 'cq-mono', textContent: `${c.sourceBranch || '—'} @ ${shortSha(c.sourceSha)}` })),
                    el('span', { textContent: `工作树：${c.worktreeId || '—'}` }),
                    el('span', {
                      className: failCount > 0 ? 'cq-badge cq-badge-danger' : '',
                      textContent: `新增失败：${failCount}`,
                    })
                  )
                ),
                el('div', null,
                  el('button', {
                    type: 'button',
                    className: `cq-btn${b === 'blocked' ? ' cq-btn-primary' : ''}`,
                    textContent: btnLabel,
                    onClick: () => openCandidate(c.changeId),
                  })
                )
              );
            })
          ))
    );
    main.appendChild(queueCard);

    if (store.cleanupPlan) {
      const plan = store.cleanupPlan;
      const items = Array.isArray(plan.items) ? plan.items : [];
      main.appendChild(el('section', { className: 'cq-card', 'data-cq-cleanup-plan': '1' },
        el('div', { className: 'cq-card-head' },
          el('div', { className: 'cq-card-title' },
            '托管工作树回收预演',
            el('span', { className: 'cq-badge cq-badge-neutral', textContent: plan.dryRun ? 'Dry-Run 只读' : 'Plan' })
          ),
          el('span', {
            className: 'cq-mono cq-muted',
            textContent: `总计 ${plan.totalCount ?? items.length} · 可回收 ${plan.eligibleCount ?? 0} · 阻断 ${plan.blockedCount ?? 0}`,
          })
        ),
        items.length === 0
          ? el('div', { className: 'cq-muted', textContent: '当前无托管临时工作树待回收。' })
          : el('div', null,
            ...items.slice(0, 8).map((item) => el('div', { className: 'cq-queue-item' },
              el('div', { className: 'cq-q-main' },
                el('div', { className: 'cq-q-head' },
                  el('span', { className: 'cq-mono', textContent: item.worktreeId }),
                  el('span', {
                    className: `cq-badge ${item.eligible ? 'cq-badge-ok' : 'cq-badge-warn'}`,
                    textContent: item.reasonCode,
                  })
                ),
                el('div', { className: 'cq-q-meta' },
                  el('span', { className: 'cq-mono', textContent: item.branch || 'detached' }),
                  el('span', { textContent: item.detail || '' })
                )
              )
            ))
          )
      ));
    }

    return main;
  }

  function renderGitPanel() {
    const main = el('main', { id: 'cq-panel-git' });
    renderCandidateEvidenceCards(main, store, {
      onSelectCandidate: (id) => openCandidate(id),
      onSelectEvidenceTab: (evTab) => {
        store.evidenceTab = evTab;
        render();
      },
      onAction: (action, change) => runAction(action, change),
    });
    return main;
  }

  function render() {
    if (!root) return;
    root.dataset.cqPanel = store.projectName || '';
    root.dataset.cqActiveTab = store.tab;
    const scroll = pane.querySelector('.team-scroll');
    if (scroll) scroll.setAttribute('data-cq-tab', store.tab);

    const wrap = el('div', { className: 'cq-wrap' });
    root.textContent = '';
    root.appendChild(wrap);

    const blockedList = store.changes.filter((c) => uiBucket(c.status) === 'blocked');
    const pendingList = store.changes.filter((c) => uiBucket(c.status) === 'pending');
    const landedList = store.changes.filter((c) => uiBucket(c.status) === 'landed');

    // Topbar
    const projectSelector = store.projectNames.length > 1
      ? el('div', { className: 'cq-proj-switcher', role: 'group', 'aria-label': '切换项目' },
        ...store.projectNames.map((nm) => el('button', {
          type: 'button',
          className: `cq-filter-btn${nm === store.projectName ? ' active' : ''}`,
          'data-cq-project': nm,
          textContent: nm,
          onClick: () => selectProject(nm),
        }))
      )
      : null;

    const topbar = el('header', { className: 'cq-topbar' },
      el('div', null,
        el('div', { className: 'cq-brand-kicker' },
          el('span', { textContent: 'Stand' }),
          el('span', { className: 'cq-live-pill', textContent: '真实后端队列投影 · 本地排队零推送' })
        ),
        el('h2', { className: 'cq-title', textContent: store.projectName ? `项目交付 · ${store.projectName}` : '项目交付' }),
        projectSelector
      ),
      el('div', { className: 'cq-topbar-actions' },
        el('nav', { className: 'cq-tabs', role: 'tablist', 'aria-label': '视图切换' },
          el('button', {
            type: 'button',
            id: 'cq-tab-project',
            className: `cq-tab-btn${store.tab === 'project' ? ' active' : ''}`,
            role: 'tab',
            'aria-selected': String(store.tab === 'project'),
            textContent: '项目面板',
            onClick: () => switchTab('project'),
          }),
          el('button', {
            type: 'button',
            id: 'cq-tab-git',
            className: `cq-tab-btn${store.tab === 'git' ? ' active' : ''}`,
            role: 'tab',
            'aria-selected': String(store.tab === 'git'),
            onClick: () => switchTab('git'),
          },
          'Git 面板',
          blockedList.length > 0
            ? el('span', { className: 'cq-badge cq-badge-danger', id: 'cq-git-tab-badge', textContent: String(blockedList.length) })
            : null
          )
        ),
        el('button', {
          type: 'button',
          className: 'cq-btn',
          'data-cq-refresh': '1',
          textContent: '刷新',
          onClick: () => loadData(),
        })
      )
    );
    wrap.appendChild(topbar);

    if (store.error) {
      wrap.appendChild(el('div', { className: 'cq-card' },
        el('div', { className: 'cq-card-title', textContent: '加载失败' }),
        el('div', { className: 'cq-muted', textContent: store.error })
      ));
      return;
    }

    // KPI Strip
    const baseTip = store.changes.find((c) => c.baseSha)?.baseSha;
    const kpiGrid = el('section', { className: 'cq-kpi-grid', 'aria-label': '交付概览' },
      el('div', { className: 'cq-kpi' },
        el('div', { className: 'cq-kpi-label', textContent: '默认集成基线' }),
        el('div', { className: 'cq-kpi-val' }, el('span', { className: 'cq-mono', textContent: shortRef(store.baselineRef) })),
        el('div', { className: 'cq-kpi-sub', textContent: `${baseTip ? `tip ${shortSha(baseTip)} · ` : ''}本地排队零推送` })
      ),
      el('button', {
        type: 'button',
        className: 'cq-kpi clickable',
        title: '点击查看阻断详情',
        onClick: () => blockedList[0] && openCandidate(blockedList[0].changeId),
      },
      el('div', { className: 'cq-kpi-label', textContent: '需要处理（门禁阻断）' }),
      el('div', { className: 'cq-kpi-val' },
        String(blockedList.length),
        el('span', { className: 'cq-badge cq-badge-danger', textContent: '保留任务树' })
      ),
      el('div', {
        className: 'cq-kpi-sub',
        textContent: blockedList[0] ? `${blockedList[0].changeId} · ${blockedList[0].specId || blockedList[0].reasonCode}` : '暂无阻断项',
      })
      ),
      el('button', {
        type: 'button',
        className: 'cq-kpi clickable',
        title: '点击查看待批准候选',
        onClick: () => pendingList[0] && openCandidate(pendingList[0].changeId),
      },
      el('div', { className: 'cq-kpi-label', textContent: '受保护分支待批准' }),
      el('div', { className: 'cq-kpi-val', id: 'cq-kpi-pending-val' },
        String(pendingList.length),
        el('span', { className: 'cq-badge cq-badge-warn', textContent: '需批准' })
      ),
      el('div', {
        className: 'cq-kpi-sub',
        textContent: pendingList[0] ? `${pendingList[0].changeId} → ${shortRef(pendingList[0].targetRef)}` : '暂无待批准项',
      })
      ),
      el('button', {
        type: 'button',
        className: 'cq-kpi clickable',
        title: '点击查看已落地记录',
        onClick: () => landedList[0] && openCandidate(landedList[0].changeId),
      },
      el('div', { className: 'cq-kpi-label', textContent: '近期已本地集成' }),
      el('div', { className: 'cq-kpi-val', id: 'cq-kpi-landed-val' },
        String(landedList.length),
        el('span', {
          className: 'cq-badge cq-badge-ok',
          textContent: store.cleanupPlan ? `可回收 ${store.cleanupPlan.eligibleCount ?? 0}` : '已记录',
        })
      ),
      el('div', { className: 'cq-kpi-sub', textContent: '0 新增失败 · 未推送远端' })
      )
    );
    wrap.appendChild(kpiGrid);

    if (store.tab === 'project') {
      wrap.appendChild(renderProjectPanel(blockedList, pendingList, landedList));
    } else {
      wrap.appendChild(renderGitPanel());
    }
  }

  store.loadData = loadData;
  store.render = render;
  store.switchTab = switchTab;
  store.openCandidate = openCandidate;
  store.selectProject = selectProject;

  if (store.projectName && store.changes.length === 0 && !store.loading) {
    loadData();
  } else {
    render();
  }
  return store;
}

/**
 * Updates the project list in the unified delivery panel and loads data if needed.
 * @param {HTMLElement} pane
 * @param {string[]} projectNames
 */
export function setDeliveryProjects(pane, projectNames) {
  const store = getStore(pane);
  if (!store) return;
  const list = Array.isArray(projectNames) ? projectNames.filter(Boolean) : [];
  store.projectNames = list;
  const nextProject = (store.projectName && list.includes(store.projectName))
    ? store.projectName
    : (list[0] || '');
  if (nextProject !== store.projectName) {
    store.projectName = nextProject;
    store.selectedId = '';
    store.loadData();
  } else {
    store.render();
  }
}

/**
 * Switches the unified delivery panel to Git 面板 for `projectName` / `changeId`
 * using the single shared store (no manual `pane.dataset.projectsView` switching).
 * @param {HTMLElement} pane
 * @param {string} projectName
 * @param {string} [changeId]
 */
export function openDeliveryGitView(pane, projectName, changeId) {
  const store = getStore(pane);
  if (!store) {
    mountProjectDeliveryPanel(pane, { projectName, initialTab: 'git', initialChangeId: changeId });
    return;
  }
  store.tab = 'git';
  if (changeId) store.selectedId = changeId;
  if (projectName && projectName !== store.projectName) {
    store.projectName = projectName;
    store.selectedId = changeId || '';
    store.loadData();
  } else {
    store.render();
  }
}
