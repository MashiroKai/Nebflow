import { h } from './dom.js';
import { t } from './i18n.js';
import { fetchBranchMergeStatus, requestBranchMerge } from './nodeData.js';

const mounted = new WeakMap();

function isMobileViewport() {
  return /mobile|android|iphone/i.test(navigator.userAgent || '') ||
    (typeof window !== 'undefined' && window.innerWidth <= 768) ||
    document.body?.classList?.contains('mobile');
}

function statusLabel(status) {
  const key = `project.branchMergeStatus.${status}`;
  const translated = t(key);
  return translated && translated !== key ? translated : (status || '');
}

export function mountBranchMerge(card, projectName) {
  if (mounted.has(card)) return mounted.get(card);
  const section = h('section', { class: 'project-branch-merge' });
  const title = h('h4', {}, t('project.branchMergeTitle'));
  const list = h('ul', { class: 'project-branch-merge-list' });
  section.append(title, list);
  card.appendChild(section);

  async function runMerge(button, item, options) {
    button.disabled = true;
    try {
      const result = await requestBranchMerge(projectName, item.taskId, item.worktreeId, options);
      if (result.status === 'approval_requested' || result.status === 'approval_required') {
        window.__showToast?.(t('project.branchMergeApprovalSent', { target: result.target || item.integrationLine }), 'info');
      }
      await refresh();
    } catch (err) {
      window.__showToast?.(String(err?.message || err), 'error');
    } finally {
      button.disabled = false;
    }
  }

  async function refresh() {
    try {
      const data = await fetchBranchMergeStatus(projectName);
      list.replaceChildren();
      const mobile = isMobileViewport();
      for (const item of data.branches || []) {
        const row = h('li', { class: 'project-branch-merge-row', 'data-status': item.status || '' });
        const name = h('strong', {}, item.branch || '');
        const state = h('span', { class: 'project-branch-merge-status' }, statusLabel(item.status));
        const shaText = item.mergeSha ? item.mergeSha.slice(0, 9) : (item.reason || '');
        const detail = h('p', {}, `+${item.ahead ?? 0} / -${item.behind ?? 0} · ${item.integrationLine || ''} · ${shaText}`);
        row.append(name, state, detail);
        if (Array.isArray(item.conflictFiles) && item.conflictFiles.length) {
          row.append(h('p', { class: 'project-branch-merge-conflicts' }, `Conflicts: ${item.conflictFiles.join(', ')}`));
        }
        if (Array.isArray(item.history) && item.history.length) {
          const latest = item.history[0];
          const histText = `${latest.at || ''} · ${latest.acceptedBy || ''} · ${(latest.mergeSha || '').slice(0, 9)}`;
          row.append(h('p', { class: 'project-branch-merge-history' }, histText));
        }
        if (item.canMerge && !item.protected && !mobile) {
          const button = h('button', { type: 'button', class: 'project-branch-merge-action' }, t('project.branchMergeAction'));
          button.addEventListener('click', () => {
            const msg = t('project.branchMergeConfirm', { branch: item.branch, target: item.integrationLine });
            const execute = () => runMerge(button, item, { confirmed: true, clientType: 'desktop' });
            if (typeof window.__showConfirm === 'function') {
              window.__showConfirm(t('project.branchMergeTitle'), msg, execute, {
                tone: 'neutral',
                confirmLabel: t('project.branchMergeAction'),
              });
            } else if (window.confirm?.(msg)) {
              execute();
            }
          });
          row.append(button);
        } else if (item.protected || (item.canMerge && mobile)) {
          const approval = h('button', { type: 'button', class: 'project-branch-merge-approval' }, t('project.branchMergeNeedsApproval'));
          approval.addEventListener('click', () => {
            runMerge(approval, item, {
              requestApproval: true,
              clientType: mobile ? 'mobile' : 'desktop',
            });
          });
          row.append(approval);
        }
        list.append(row);
      }
      if (!list.childElementCount) list.append(h('li', {}, t('project.branchMergeEmpty')));
    } catch { /* keep last known snapshot during transient network failures */ }
  }

  section.addEventListener('branch-merge-refresh', refresh);
  refresh();
  const instance = { refresh };
  mounted.set(card, instance);
  return instance;
}
