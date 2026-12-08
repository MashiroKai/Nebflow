// changeQueuePanel.js — Stand 变更申请/验收队列双面板（P4 权威原型对齐，接入真实后端）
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
 * Mounts a compact live summary bar inside a `.project-card`.
 * @param {HTMLElement} card
 * @param {string} projectName
 * @param {(opts?: {initialTab?: 'project'|'git', initialChangeId?: string}) => void} onOpen
 */
export function mountChangeQueueSummary(card, projectName, onOpen) {
  if (!card || card.dataset.cqSummaryMounted === '1') return;
  card.dataset.cqSummaryMounted = '1';

  const bar = el('div', { className: 'cq-summary-bar', 'data-cq-summary': projectName });
  const badges = el('div', { className: 'cq-summary-badges' },
    el('span', { className: 'cq-badge cq-badge-neutral', textContent: '交付队列加载中…' })
  );
  const openBtn = el('button', {
    type: 'button',
    className: 'cq-btn',
    'data-cq-open': projectName,
    textContent: '交付队列',
    onClick: () => onOpen && onOpen({ initialTab: 'project' }),
  });
  bar.appendChild(badges);
  bar.appendChild(openBtn);
  card.appendChild(bar);

  Promise.allSettled([
    fetchProjectChanges(projectName),
    fetchProjectCleanupPlan(projectName),
  ]).then(([chgRes, planRes]) => {
    if (!bar.isConnected) return;
    badges.textContent = '';
    if (chgRes.status !== 'fulfilled') {
      badges.appendChild(el('span', { className: 'cq-badge cq-badge-neutral', textContent: '交付队列暂不可用' }));
      return;
    }
    const changes = Array.isArray(chgRes.value?.changes) ? chgRes.value.changes : [];
    const blocked = changes.filter((c) => uiBucket(c.status) === 'blocked').length;
    const pending = changes.filter((c) => uiBucket(c.status) === 'pending').length;
    const landed = changes.filter((c) => uiBucket(c.status) === 'landed').length;
    if (blocked > 0) {
      badges.appendChild(el('span', { className: 'cq-badge cq-badge-danger', textContent: `阻断 ${blocked}` }));
    }
    if (pending > 0) {
      badges.appendChild(el('span', { className: 'cq-badge cq-badge-warn', textContent: `待处理 ${pending}` }));
    }
    badges.appendChild(el('span', { className: 'cq-badge cq-badge-ok', textContent: `已落地 ${landed}` }));
    if (planRes.status === 'fulfilled' && planRes.value) {
      badges.appendChild(el('span', {
        className: 'cq-badge cq-badge-neutral',
        textContent: `可回收 ${planRes.value.eligibleCount ?? 0}/${planRes.value.totalCount ?? 0}`,
      }));
    }
  });
}

/**
 * Opens the full dual-panel Change Queue view inside `pane`.
 * @param {HTMLElement} pane
 * @param {string} projectName
 * @param {{initialTab?: 'project'|'git', initialChangeId?: string, onBack?: () => void}} [opts]
 */
export function openChangeQueuePanel(pane, projectName, opts = {}) {
  pane.dataset.projectsView = 'change-queue';
  pane.textContent = '';

  const state = {
    tab: /** @type {'project'|'git'} */ (opts.initialTab === 'git' ? 'git' : 'project'),
    filter: 'all',
    stepIdx: 0,
    rehearseOpen: true,
    evidenceTab: /** @type {'scenario'|'test'|'run'} */ ('scenario'),
    selectedId: opts.initialChangeId || '',
    baselineRef: 'refs/heads/feat/base',
    changes: /** @type {any[]} */ ([]),
    cleanupPlan: /** @type {any} */ (null),
    loading: true,
    error: '',
    notice: '',
    busyAction: false,
  };

  const navBar = el('div', { className: 'flowmap-nav-bar' },
    el('button', {
      type: 'button',
      className: 'ds-btn flowmap-back-btn cq-nav-btn',
      'data-cq-back': '1',
      textContent: '← 返回项目列表',
      onClick: () => {
        if (typeof opts.onBack === 'function') opts.onBack();
      },
    }),
    el('span', { className: 'delegate-chain-title', textContent: `项目交付 · ${projectName}` }),
    el('span', { className: 'flowmap-summary flowmap-nav-summary' }),
    el('button', {
      type: 'button',
      className: 'ds-btn cq-btn cq-nav-btn',
      'data-cq-refresh': '1',
      textContent: '刷新',
      onClick: () => loadData(),
    })
  );

  const body = el('div', { className: 'flowmap-view-body cq-view-body' });
  const root = el('div', { className: 'cq-view', 'data-cq-panel': projectName });
  const wrap = el('div', { className: 'cq-wrap' });
  root.appendChild(wrap);
  body.appendChild(root);
  pane.appendChild(navBar);
  pane.appendChild(body);

  async function loadData() {
    state.loading = true;
    state.error = '';
    render();
    try {
      const [chgData, planData] = await Promise.all([
        fetchProjectChanges(projectName),
        fetchProjectCleanupPlan(projectName).catch(() => null),
      ]);
      state.baselineRef = chgData?.baselineRef || 'refs/heads/feat/base';
      state.changes = Array.isArray(chgData?.changes) ? chgData.changes : [];
      state.cleanupPlan = planData;
      if (!state.selectedId || !state.changes.some((c) => c.changeId === state.selectedId)) {
        const firstBlocked = state.changes.find((c) => uiBucket(c.status) === 'blocked');
        state.selectedId = (firstBlocked || state.changes[0])?.changeId || '';
      }
    } catch (err) {
      state.error = err instanceof Error ? err.message : String(err);
    } finally {
      state.loading = false;
      render();
    }
  }

  /** @param {'project'|'git'} nextTab */
  function switchTab(nextTab) {
    state.tab = nextTab;
    render();
  }

  /** @param {string} id */
  function openCandidate(id) {
    state.selectedId = id;
    state.notice = '';
    switchTab('git');
  }

  /** @param {string} action @param {any} change */
  async function runAction(action, change) {
    if (state.busyAction) return;
    state.busyAction = true;
    state.notice = '';
    render();
    try {
      const body = action === 'approve'
        ? { candidateSha: change.candidateSha || change.sourceSha, policyVersion: change.policyVersion || 1 }
        : {};
      await postProjectChangeAction(projectName, change.changeId, action, body);
      state.notice = `已提交 ${action} 请求（${change.changeId}），正在同步服务端最新状态。`;
      await loadData();
    } catch (err) {
      state.notice = `操作失败：${err instanceof Error ? err.message : String(err)}`;
      state.busyAction = false;
      render();
    } finally {
      state.busyAction = false;
    }
  }

  function render() {
    wrap.textContent = '';
    const blockedList = state.changes.filter((c) => uiBucket(c.status) === 'blocked');
    const pendingList = state.changes.filter((c) => uiBucket(c.status) === 'pending');
    const landedList = state.changes.filter((c) => uiBucket(c.status) === 'landed');

    // Topbar
    const topbar = el('header', { className: 'cq-topbar' },
      el('div', null,
        el('div', { className: 'cq-brand-kicker' },
          el('span', { textContent: 'Stand' }),
          el('span', { className: 'cq-live-pill', textContent: '真实后端队列投影 · 本地排队零推送' })
        ),
        el('h2', { className: 'cq-title', textContent: `项目交付 · ${projectName}` })
      ),
      el('nav', { className: 'cq-tabs', role: 'tablist', 'aria-label': '视图切换' },
        el('button', {
          type: 'button',
          id: 'cq-tab-project',
          className: `cq-tab-btn${state.tab === 'project' ? ' active' : ''}`,
          role: 'tab',
          'aria-selected': String(state.tab === 'project'),
          textContent: '项目面板',
          onClick: () => switchTab('project'),
        }),
        el('button', {
          type: 'button',
          id: 'cq-tab-git',
          className: `cq-tab-btn${state.tab === 'git' ? ' active' : ''}`,
          role: 'tab',
          'aria-selected': String(state.tab === 'git'),
          onClick: () => switchTab('git'),
        },
        'Git 面板',
        blockedList.length > 0
          ? el('span', { className: 'cq-badge cq-badge-danger', id: 'cq-git-tab-badge', textContent: String(blockedList.length) })
          : null
        )
      )
    );
    wrap.appendChild(topbar);

    if (state.error) {
      wrap.appendChild(el('div', { className: 'cq-card' },
        el('div', { className: 'cq-card-title', textContent: '加载失败' }),
        el('div', { className: 'cq-muted', textContent: state.error })
      ));
      return;
    }

    // KPI Strip
    const baseTip = state.changes.find((c) => c.baseSha)?.baseSha;
    const kpiGrid = el('section', { className: 'cq-kpi-grid', 'aria-label': '交付概览' },
      el('div', { className: 'cq-kpi' },
        el('div', { className: 'cq-kpi-label', textContent: '默认集成基线' }),
        el('div', { className: 'cq-kpi-val' }, el('span', { className: 'cq-mono', textContent: shortRef(state.baselineRef) })),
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
          textContent: state.cleanupPlan ? `可回收 ${state.cleanupPlan.eligibleCount ?? 0}` : '已记录',
        })
      ),
      el('div', { className: 'cq-kpi-sub', textContent: '0 新增失败 · 未推送远端' })
      )
    );
    wrap.appendChild(kpiGrid);

    if (state.tab === 'project') {
      wrap.appendChild(renderProjectPanel(blockedList, pendingList, landedList));
    } else {
      wrap.appendChild(renderGitPanel());
    }
  }

  /**
   * @param {any[]} blockedList
   * @param {any[]} pendingList
   * @param {any[]} landedList
   */
  function renderProjectPanel(blockedList, pendingList, landedList) {
    const main = el('main', { id: 'cq-panel-project' });

    // Policy & 4-step rehearsal card
    const activeStep = STEPS[state.stepIdx] || STEPS[0];
    const policyCard = el('section', { className: 'cq-card' },
      el('div', { className: 'cq-card-head' },
        el('div', { className: 'cq-card-title', textContent: '默认交付策略' }),
        el('button', {
          type: 'button',
          className: 'cq-btn',
          id: 'cq-btn-toggle-rehearse',
          textContent: state.rehearseOpen ? '收起规则预演' : '预演这条规则',
          onClick: () => {
            state.rehearseOpen = !state.rehearseOpen;
            render();
          },
        })
      ),
      el('div', { className: 'cq-rule-chips' },
        el('span', { className: 'cq-chip' }, '普通任务 → ', el('strong', { className: 'cq-mono', textContent: shortRef(state.baselineRef) })),
        el('span', { className: 'cq-chip' }, '门禁条件：', el('strong', { textContent: '无新增失败' })),
        el('span', { className: 'cq-chip' }, '清理边界：', el('strong', { textContent: '仅回收托管临时树' })),
        el('span', { className: 'cq-chip' }, '远端边界：', el('strong', { textContent: '本地集成，不自动推送' })),
        el('span', { className: 'cq-chip' }, el('strong', { className: 'cq-mono', textContent: 'main / release' }), ' 需人工批准')
      ),
      state.rehearseOpen ? el('div', { id: 'cq-rehearse-box' },
        el('div', { className: 'cq-muted', textContent: '点击任一阶段预演这条规则的执行动作与失败边界：' }),
        el('div', { className: 'cq-stepper', role: 'tablist', 'aria-label': '规则预演步骤' },
          ...STEPS.map((s, idx) => el('button', {
            type: 'button',
            className: `cq-step${state.stepIdx === idx ? ' active' : ''}`,
            'data-step': String(idx),
            onClick: () => {
              state.stepIdx = idx;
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

    // Delivery queue card
    const filtered = state.changes.filter((c) => state.filter === 'all' || uiBucket(c.status) === state.filter);
    const filterButtons = [
      { key: 'all', label: `全部 (${state.changes.length})` },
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
            className: `cq-filter-btn${state.filter === fb.key ? ' active' : ''}`,
            'data-filter': fb.key,
            textContent: fb.label,
            onClick: () => {
              state.filter = fb.key;
              render();
            },
          }))
        )
      ),
      state.loading && state.changes.length === 0
        ? el('div', { className: 'cq-muted', textContent: '正在加载真实变更队列…' })
        : (filtered.length === 0
          ? el('div', { className: 'cq-muted', textContent: '当前筛选下暂无条目。' })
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

    // Cleanup plan card (/cleanup-plan)
    if (state.cleanupPlan) {
      const plan = state.cleanupPlan;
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
    const c = state.changes.find((item) => item.changeId === state.selectedId) || state.changes[0];

    if (!c) {
      main.appendChild(el('div', { className: 'cq-card' },
        el('div', { className: 'cq-card-title', textContent: '暂无变更申请' }),
        el('div', { className: 'cq-muted', textContent: '当任务通过提交接口入队后，可在此查看 B + S → M 候选与证据链。' })
      ));
      return main;
    }

    // Candidate Switcher
    const switcher = el('div', { className: 'cq-cand-switcher', 'aria-label': '切换候选' },
      ...state.changes.map((item) => {
        const b = uiBucket(item.status);
        const badgeText = b === 'blocked'
          ? `失败 ${Array.isArray(item.newFailures) ? item.newFailures.length : 1}`
          : (b === 'pending' ? '待批' : '已落');
        return el('button', {
          type: 'button',
          className: `cq-cand-pill${item.changeId === c.changeId ? ' active' : ''}`,
          'data-cand-id': item.changeId,
          onClick: () => openCandidate(item.changeId),
        },
        el('span', { className: 'cq-mono', textContent: item.changeId }),
        el('span', { className: 'cq-muted', textContent: shortRef(item.targetRef) }),
        el('span', { className: statusBadgeClass(item), textContent: badgeText })
        );
      })
    );
    main.appendChild(switcher);

    // B + S -> M Card
    const b = uiBucket(c.status);
    const candBoxClass = b === 'blocked' ? 'cand-blocked' : (b === 'pending' ? 'cand-pending' : 'cand-landed');
    const candLabel = b === 'blocked'
      ? `候选 M（未落地 · ref 未推进）`
      : (b === 'pending'
        ? `候选 M（门禁通过 · 等批准 @ ${shortSha(c.candidateSha || c.sourceSha)}）`
        : `候选 M（已本地集成 @ ${shortSha(c.candidateSha || c.sourceSha)}）`);
    const failCount = Array.isArray(c.newFailures) ? c.newFailures.length : 0;

    main.appendChild(el('section', { className: 'cq-card', id: 'cq-git-candidate-card' },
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
      if (state.evidenceTab === 'scenario') {
        const specLine = constraints.map((ct) => `${ct.specId} (${ct.assertionId})`).join('\n') || (c.specId || '无约束声明');
        return {
          title: `设计场景 · ${c.specId || 'OpenSpec'}`,
          summary: 'OpenSpec 场景与可执行约束声明，面板请求严禁绕过门禁直接推进 ref。',
          code: `Spec: ${specLine}\nTarget: ${shortRef(c.targetRef)}\nGateMode: ${c.gateMode || 'strict'}`,
        };
      }
      if (state.evidenceTab === 'test') {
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

    main.appendChild(el('section', { className: 'cq-card', id: 'cq-git-evidence-card' },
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
          className: `cq-ev-tab${state.evidenceTab === 'scenario' ? ' active' : ''}`,
          'data-ev-tab': 'scenario',
          textContent: '1. 设计场景',
          onClick: () => { state.evidenceTab = 'scenario'; render(); },
        }),
        el('button', {
          type: 'button',
          className: `cq-ev-tab${state.evidenceTab === 'test' ? ' active' : ''}`,
          'data-ev-tab': 'test',
          textContent: '2. 行为测试',
          onClick: () => { state.evidenceTab = 'test'; render(); },
        }),
        el('button', {
          type: 'button',
          className: `cq-ev-tab${state.evidenceTab === 'run' ? ' active' : ''}`,
          'data-ev-tab': 'run',
          textContent: '3. 本轮证据',
          onClick: () => { state.evidenceTab = 'run'; render(); },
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
    const canCancel = allowed.includes('cancel');

    const cleanupMatch = Array.isArray(state.cleanupPlan?.items)
      ? state.cleanupPlan.items.find((it) => it.worktreeId === c.worktreeId)
      : null;
    const worktreeDesc = cleanupMatch
      ? `${cleanupMatch.worktreePath}（${cleanupMatch.reasonCode}：${cleanupMatch.detail}）`
      : (c.worktreePath || c.worktreeId || '—');

    const actionControls = el('div', { className: 'cq-filters' });
    if (canApprove) {
      actionControls.appendChild(el('button', {
        type: 'button',
        className: 'cq-btn cq-btn-primary',
        'data-cq-action': 'approve',
        disabled: state.busyAction,
        textContent: `批准本地集成 ${shortRef(c.targetRef)}`,
        onClick: () => runAction('approve', c),
      }));
    }
    if (canCancel) {
      actionControls.appendChild(el('button', {
        type: 'button',
        className: 'cq-btn',
        'data-cq-action': 'cancel',
        disabled: state.busyAction,
        textContent: '取消申请',
        onClick: () => runAction('cancel', c),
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

    main.appendChild(el('section', { className: 'cq-card', id: 'cq-git-audit-card' },
      el('div', { className: 'cq-card-head' },
        el('div', { className: 'cq-card-title', textContent: '回收与审计' }),
        el('span', { className: 'cq-mono cq-muted', textContent: c.auditId || c.changeId })
      ),
      el('div', { className: 'cq-kv-list' },
        el('div', { className: 'cq-kv-k', textContent: '工作树状态' }),
        el('div', { textContent: worktreeDesc }),
        el('div', { className: 'cq-kv-k', textContent: '原任务地址' }),
        el('div', { className: 'cq-mono', textContent: c.taskId ? `task://${projectName}/${c.taskId}` : '—' }),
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
      state.notice ? el('div', { className: 'cq-inline-notice', textContent: state.notice }) : null
    ));

    return main;
  }

  loadData();
}
