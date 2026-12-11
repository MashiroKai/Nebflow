// changeQueuePanel.js — Stand 项目交付统一挂载模块（极简队列视图 + 共用申请对象 + 真实后端端点）
import {
  fetchProjectChanges,
  fetchProjectCleanupPlan,
  postProjectChangeAction,
} from './nodeData.js';
import { bindUiSegmentedBar } from './uiKit.js';

const STEPS = [
  { num: '01', shortName: '独立工作树', body: '任务在托管 worktree 中隔离执行，不污染主仓工作区。' },
  { num: '02', shortName: '候选验收', body: '基于基线 B 与源 S 合成候选 M，仅新增失败 = 0 时放行。' },
  { num: '03', shortName: '本地集成', body: '合入本地目标分支，不自动推送；main / release 需人工批准。' },
  { num: '04', shortName: '托管回收', body: '仅在落地后安全回收托管临时树，失败或外部目录不回收。' },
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
function statusShortLabel(c) {
  switch (c.status) {
    case 'blocked':
    case 'needs_revision':
      return '阻断';
    case 'awaiting_approval':
      return '待批';
    case 'landed':
      return '已落';
    case 'ready':
      return '待落地';
    case 'queued':
      return '排队';
    case 'validating':
      return '验收中';
    case 'landing':
      return '落地中';
    case 'cancelled':
      return '已取消';
    case 'superseded':
      return '已替代';
    default:
      return String(c.status || '未知');
  }
}

/** @param {any} c */
function statusDotClass(c) {
  const b = uiBucket(c.status);
  if (b === 'blocked') return 'cq-dot is-danger';
  if (b === 'pending') return 'cq-dot is-warn';
  if (b === 'landed') return 'cq-dot is-ok';
  return 'cq-dot';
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
 * Renders the Candidate, Evidence Chain (场景 / 测试 / 日志), and Actions
 * inside one flat opaque surface with 1px dividers (no nested cards or debug noise).
 * @param {HTMLElement} container
 * @param {any} store
 * @param {{onSelectCandidate?: (id: string) => void, onSelectEvidenceTab?: (tab: 'scenario'|'test'|'run') => void, onAction?: (action: string, change: any) => void}} handlers
 */
export function renderCandidateEvidenceCards(container, store, handlers = {}) {
  const c = getSelectedChange(store);
  if (!c) {
    container.appendChild(el('div', { className: 'cq-empty', textContent: '暂无变更申请' }));
    return;
  }

  // Candidate Switcher
  const switcher = el('div', { className: 'cq-cand-switcher', 'aria-label': '切换候选' },
    ...store.changes.map((item) => el('button', {
      type: 'button',
      className: `cq-cand-pill${item.changeId === c.changeId ? ' active' : ''}`,
      'data-cand-id': item.changeId,
      onClick: () => handlers.onSelectCandidate && handlers.onSelectCandidate(item.changeId),
    },
    el('span', { className: statusDotClass(item) }),
    el('span', { className: 'cq-mono', textContent: item.changeId }),
    el('span', { className: 'cq-muted', textContent: statusShortLabel(item) })
    ))
  );
  container.appendChild(switcher);

  // 1. Candidate Header Section
  const b = uiBucket(c.status);
  const failCount = Array.isArray(c.newFailures) ? c.newFailures.length : 0;
  const candSha = shortSha(c.candidateSha || c.sourceSha);
  const titleText = c.title || c.specId || c.changeId;

  const panel = el('div', { className: 'cq-panel' });

  panel.appendChild(el('section', {
    className: 'cq-section',
    id: 'cq-git-candidate-card',
    'data-selected-change-id': c.changeId,
  },
  el('div', { className: 'cq-git-head' },
    el('div', { className: 'cq-git-title', textContent: titleText }),
    el('span', { className: `cq-status-pill is-${b}`, textContent: statusShortLabel(c) })
  ),
  el('div', { className: 'cq-git-route cq-mono' },
    el('span', { textContent: `${c.sourceBranch || '—'} → ${shortRef(c.targetRef)}` }),
    el('span', { className: 'cq-muted', textContent: `· @ ${candSha}` }),
    el('span', { className: 'cq-muted', textContent: `· 新增失败 ${failCount}` })
  )
  ));

  // 2. Evidence Section (场景 / 测试 / 日志)
  const constraints = Array.isArray(c.constraints) ? c.constraints : [];
  const evContent = (() => {
    if (store.evidenceTab === 'scenario') {
      const specLine = constraints.map((ct) => `${ct.specId} (${ct.assertionId})`).join('\n') || (c.specId || '无约束声明');
      return {
        summary: `目标 ${shortRef(c.targetRef)} · ${c.specId || 'OpenSpec'}`,
        code: specLine,
      };
    }
    if (store.evidenceTab === 'test') {
      const selectors = constraints.map((ct) => `${ct.assertionId} -> ${ct.testSelector}`).join('\n') || '未绑定测试选择器';
      return {
        summary: `${constraints.length} 项行为断言`,
        code: selectors,
      };
    }
    const lines = [];
    if (c.roundNumber != null) lines.push(`Round #${c.roundNumber}`);
    if (c.reasonCode) lines.push(`Reason: ${c.reasonCode}`);
    if (failCount > 0) lines.push(`Failures: ${c.newFailures.join(', ')}`);
    if (Array.isArray(c.conflictFiles) && c.conflictFiles.length > 0) {
      lines.push(`Conflicts: ${c.conflictFiles.join(', ')}`);
    }
    return {
      summary: c.detail || (failCount > 0 ? '门禁检查未通过' : '门禁验收通过'),
      code: lines.join('\n') || '无额外日志',
    };
  })();

  const evTabsEl = el('div', { className: 'ui-seg-bar ui-seg-bar--inline ui-seg-bar--compact cq-ev-tabs', role: 'tablist', 'aria-label': '门禁证据' },
    el('button', {
      type: 'button',
      className: `ui-seg-tab cq-ev-tab${store.evidenceTab === 'scenario' ? ' active' : ''}`,
      role: 'tab',
      'aria-selected': String(store.evidenceTab === 'scenario'),
      'data-ev-tab': 'scenario',
      textContent: '场景',
      onClick: () => handlers.onSelectEvidenceTab && handlers.onSelectEvidenceTab('scenario'),
    }),
    el('button', {
      type: 'button',
      className: `ui-seg-tab cq-ev-tab${store.evidenceTab === 'test' ? ' active' : ''}`,
      role: 'tab',
      'aria-selected': String(store.evidenceTab === 'test'),
      'data-ev-tab': 'test',
      textContent: '测试',
      onClick: () => handlers.onSelectEvidenceTab && handlers.onSelectEvidenceTab('test'),
    }),
    el('button', {
      type: 'button',
      className: `ui-seg-tab cq-ev-tab${store.evidenceTab === 'run' ? ' active' : ''}`,
      role: 'tab',
      'aria-selected': String(store.evidenceTab === 'run'),
      'data-ev-tab': 'run',
      textContent: '日志',
      onClick: () => handlers.onSelectEvidenceTab && handlers.onSelectEvidenceTab('run'),
    })
  );
  bindUiSegmentedBar(evTabsEl);

  panel.appendChild(el('section', { className: 'cq-section', id: 'cq-git-evidence-card' },
    el('div', { className: 'cq-section-head' },
      evTabsEl,
      el('span', { className: 'cq-muted cq-fs-sm', textContent: evContent.summary })
    ),
    el('pre', { className: 'cq-code-block', textContent: evContent.code })
  ));

  // 3. Actions & Recycle Section (server-driven allowedActions + disabledActions)
  const allowed = Array.isArray(c.allowedActions) ? c.allowedActions : [];
  const disabledMap = (c.disabledActions && typeof c.disabledActions === 'object') ? c.disabledActions : {};
  const bypassAllowed = allowed.includes('bypass_gate');
  const bypassReason = String(disabledMap.bypass_gate || c.reasonCode || '');
  const canApprove = allowed.includes('approve');
  const approveReason = String(disabledMap.approve || '');
  const canCancel = allowed.includes('cancel');
  const cancelReason = String(disabledMap.cancel || '');

  const actionControls = el('div', { className: 'cq-actions-row' });
  const disabledReasons = [];

  if (canApprove || approveReason) {
    actionControls.appendChild(el('button', {
      type: 'button',
      className: 'cq-btn cq-btn-primary',
      'data-cq-action': 'approve',
      disabled: store.busyAction || !canApprove,
      title: !canApprove ? approveReason : '',
      textContent: `批准集成 ${shortRef(c.targetRef)}`,
      onClick: () => canApprove && handlers.onAction && handlers.onAction('approve', c),
    }));
    if (!canApprove && approveReason) disabledReasons.push(approveReason);
  }
  if (canCancel || cancelReason) {
    actionControls.appendChild(el('button', {
      type: 'button',
      className: 'cq-btn',
      'data-cq-action': 'cancel',
      disabled: store.busyAction || !canCancel,
      title: !canCancel ? cancelReason : '',
      textContent: '取消申请',
      onClick: () => canCancel && handlers.onAction && handlers.onAction('cancel', c),
    }));
    if (!canCancel && cancelReason) disabledReasons.push(cancelReason);
  }
  if (b === 'blocked' || !bypassAllowed) {
    actionControls.appendChild(el('button', {
      type: 'button',
      className: 'cq-btn',
      'data-cq-action': 'bypass_gate',
      disabled: !bypassAllowed,
      title: bypassReason,
      textContent: '绕过测试强制落地',
    }));
    if (!bypassAllowed && bypassReason) disabledReasons.push(bypassReason);
  }

  panel.appendChild(el('section', { className: 'cq-section', id: 'cq-git-audit-card' },
    actionControls,
    disabledReasons.length > 0
      ? el('div', { className: 'cq-muted cq-fs-sm cq-disabled-note', textContent: disabledReasons[0] })
      : null,
    c.worktreeId || c.taskId
      ? el('div', {
        className: 'cq-muted cq-fs-sm cq-mono cq-meta-foot',
        textContent: [c.worktreeId ? `树 ${c.worktreeId}` : '', c.taskId ? `任务 ${c.taskId}` : ''].filter(Boolean).join(' · '),
      })
      : null,
    store.notice ? el('div', { className: 'cq-inline-notice', textContent: store.notice }) : null
  ));

  container.appendChild(panel);
}

/**
 * Single unified mount entry for the Projects delivery panel.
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
      policyOpen: false,
      cleanupOpen: false,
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
      store.notice = `已提交 ${action}（${change.changeId}），状态已同步。`;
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

    // Single-line collapsible policy bar (default collapsed so queue is the hero)
    const activeStep = STEPS[store.stepIdx] || STEPS[0];
    const policyCard = el('div', { className: 'cq-policy-strip' },
      el('button', {
        type: 'button',
        className: 'cq-policy-toggle',
        id: 'cq-btn-toggle-rehearse',
        'aria-expanded': String(store.policyOpen),
        onClick: () => {
          store.policyOpen = !store.policyOpen;
          render();
        },
      },
      el('span', { className: 'cq-policy-summary', textContent: `策略：→ ${shortRef(store.baselineRef)} · 无新增失败 · 仅本地` }),
      el('span', { className: 'cq-muted', textContent: store.policyOpen ? '收起 ▴' : '展开 ▾' })
      ),
      store.policyOpen ? el('div', { id: 'cq-rehearse-box', className: 'cq-policy-body' },
        el('div', { className: 'cq-rule-chips' },
          el('span', { className: 'cq-chip', textContent: `普通任务 → ${shortRef(store.baselineRef)}` }),
          el('span', { className: 'cq-chip', textContent: '门禁：无新增失败' }),
          el('span', { className: 'cq-chip', textContent: '仅回收托管树' }),
          el('span', { className: 'cq-chip', textContent: '本地集成不推送' }),
          el('span', { className: 'cq-chip', textContent: 'main/release 需批准' })
        ),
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
          el('span', { className: 'cq-mono cq-muted', textContent: s.num }),
          el('span', { textContent: s.shortName })
          ))
        ),
        el('div', { className: 'cq-step-detail', id: 'cq-step-detail', textContent: activeStep.body })
      ) : null
    );
    main.appendChild(policyCard);

    // Single unified queue view (clean 1px divider list, 2 lines per item)
    const filtered = store.changes.filter((c) => store.filter === 'all' || uiBucket(c.status) === store.filter);
    const filterButtons = [
      { key: 'all', label: `全部 ${store.changes.length}` },
      { key: 'blocked', label: `阻断 ${blockedList.length}` },
      { key: 'pending', label: `待批 ${pendingList.length}` },
      { key: 'landed', label: `已落 ${landedList.length}` },
    ];
    const queueCard = el('section', { className: 'cq-panel' },
      el('div', { className: 'cq-queue-head' },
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
        ? el('div', { className: 'cq-empty', textContent: '加载中…' })
        : (filtered.length === 0
          ? el('div', { className: 'cq-empty', textContent: store.projectName ? '当前筛选下暂无条目' : '请先挂载项目' })
          : el('div', { id: 'cq-queue-list', className: 'cq-queue-list' },
            ...filtered.map((c) => {
              const b = uiBucket(c.status);
              return el('button', {
                type: 'button',
                className: `cq-queue-item is-${b}`,
                'data-change-id': c.changeId,
                onClick: () => openCandidate(c.changeId),
              },
              el('div', { className: 'cq-q-row1' },
                el('span', { className: 'cq-q-title', textContent: c.title || c.specId || c.changeId }),
                el('span', { className: `cq-status-pill is-${b}`, textContent: statusShortLabel(c) })
              ),
              el('div', { className: 'cq-q-row2 cq-mono' },
                el('span', { textContent: `${c.sourceBranch || '—'} → ${shortRef(c.targetRef)} · ${c.changeId}` })
              )
              );
            })
          ))
    );
    main.appendChild(queueCard);

    // Compact collapsible cleanup plan summary (/cleanup-plan)
    if (store.cleanupPlan) {
      const plan = store.cleanupPlan;
      const items = Array.isArray(plan.items) ? plan.items : [];
      main.appendChild(el('div', { className: 'cq-policy-strip', 'data-cq-cleanup-plan': '1' },
        el('button', {
          type: 'button',
          className: 'cq-policy-toggle',
          'aria-expanded': String(store.cleanupOpen),
          onClick: () => {
            store.cleanupOpen = !store.cleanupOpen;
            render();
          },
        },
        el('span', {
          className: 'cq-policy-summary',
          textContent: `工作树回收：可回收 ${plan.eligibleCount ?? 0} / 总计 ${plan.totalCount ?? items.length}`,
        }),
        el('span', { className: 'cq-muted', textContent: store.cleanupOpen ? '收起 ▴' : '展开 ▾' })
        ),
        store.cleanupOpen ? el('div', { className: 'cq-cleanup-list' },
          items.length === 0
            ? el('div', { className: 'cq-empty', textContent: '无托管临时树' })
            : items.slice(0, 8).map((item) => el('div', { className: 'cq-cleanup-row cq-mono' },
              el('span', { textContent: `${item.worktreeId} · ${item.branch || 'detached'}` }),
              el('span', { className: 'cq-muted', textContent: item.reasonCode })
            ))
        ) : null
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

    // 1-row minimal topbar: segmented switch + optional project pill + icon refresh
    const cqTabsEl = el('nav', { className: 'ui-seg-bar ui-seg-bar--inline ui-seg-bar--compact cq-tabs', role: 'tablist', 'aria-label': '视图切换' },
      el('button', {
        type: 'button',
        id: 'cq-tab-project',
        className: `ui-seg-tab cq-tab-btn${store.tab === 'project' ? ' active' : ''}`,
        role: 'tab',
        'aria-selected': String(store.tab === 'project'),
        textContent: '队列',
        onClick: () => switchTab('project'),
      }),
      el('button', {
        type: 'button',
        id: 'cq-tab-git',
        className: `ui-seg-tab cq-tab-btn${store.tab === 'git' ? ' active' : ''}`,
        role: 'tab',
        'aria-selected': String(store.tab === 'git'),
        textContent: 'Git',
        onClick: () => switchTab('git'),
      },
      'Git',
      blockedList.length > 0
        ? el('span', { className: 'cq-tab-count', id: 'cq-git-tab-badge', textContent: String(blockedList.length) })
        : null
      )
    );
    bindUiSegmentedBar(cqTabsEl);

    const topbar = el('header', { className: 'cq-topbar' },
      el('div', { className: 'cq-topbar-left' },
        cqTabsEl,
        store.projectNames.length > 1
          ? el('div', { className: 'cq-proj-switcher', role: 'group', 'aria-label': '切换项目' },
            ...store.projectNames.map((nm) => el('button', {
              type: 'button',
              className: `cq-filter-btn${nm === store.projectName ? ' active' : ''}`,
              'data-cq-project': nm,
              textContent: nm,
              onClick: () => selectProject(nm),
            }))
          )
          : (store.projectName ? el('span', { className: 'cq-proj-name cq-mono', textContent: store.projectName }) : null)
      ),
      el('button', {
        type: 'button',
        className: 'cq-icon-btn',
        'data-cq-refresh': '1',
        title: '刷新',
        'aria-label': '刷新',
        textContent: '↻',
        onClick: () => loadData(),
      })
    );
    wrap.appendChild(topbar);

    if (store.error) {
      wrap.appendChild(el('div', { className: 'cq-panel cq-empty', textContent: `加载失败：${store.error}` }));
      return;
    }

    // Compact 1-bar KPI Strip (short value + 2-4 char label, zero wrapping)
    const kpiGrid = el('section', { className: 'cq-kpi-grid', 'aria-label': '交付概览' },
      el('div', { className: 'cq-kpi' },
        el('span', { className: 'cq-kpi-val cq-mono', textContent: shortRef(store.baselineRef) }),
        el('span', { className: 'cq-kpi-label', textContent: '基线' })
      ),
      el('button', {
        type: 'button',
        className: 'cq-kpi clickable',
        title: '查看阻断项',
        onClick: () => blockedList[0] && openCandidate(blockedList[0].changeId),
      },
      el('span', { className: 'cq-dot is-danger' }),
      el('span', { className: 'cq-kpi-val', textContent: String(blockedList.length) }),
      el('span', { className: 'cq-kpi-label', textContent: '阻断' })
      ),
      el('button', {
        type: 'button',
        className: 'cq-kpi clickable',
        title: '查看待批项',
        onClick: () => pendingList[0] && openCandidate(pendingList[0].changeId),
      },
      el('span', { className: 'cq-dot is-warn' }),
      el('span', { className: 'cq-kpi-val', id: 'cq-kpi-pending-val', textContent: String(pendingList.length) }),
      el('span', { className: 'cq-kpi-label', textContent: '待批' })
      ),
      el('button', {
        type: 'button',
        className: 'cq-kpi clickable',
        title: '查看已落项',
        onClick: () => landedList[0] && openCandidate(landedList[0].changeId),
      },
      el('span', { className: 'cq-dot is-ok' }),
      el('span', { className: 'cq-kpi-val', id: 'cq-kpi-landed-val', textContent: String(landedList.length) }),
      el('span', { className: 'cq-kpi-label', textContent: '已落' })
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
