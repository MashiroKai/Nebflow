import { h } from './dom.js';
import { t } from './i18n.js';
import { fetchBranchMergeStatus, requestBranchMerge } from './nodeData.js';

const mounted = new WeakMap();
export function mountBranchMerge(card, projectName) {
  if (mounted.has(card)) return mounted.get(card);
  const section = h('section', { class: 'project-branch-merge' });
  const title = h('h4', {}, t('project.branchMergeTitle'));
  const list = h('ul', { class: 'project-branch-merge-list' });
  section.append(title, list);
  card.appendChild(section);

  async function refresh() {
    try {
      const data = await fetchBranchMergeStatus(projectName);
      list.replaceChildren();
      for (const item of data.branches || []) {
        const row = h('li', { class: 'project-branch-merge-row' });
        const name = h('strong', {}, item.branch || '');
        const state = h('span', {}, item.status || '');
        const detail = h('p', {}, `${item.ahead ?? 0} ahead / ${item.behind ?? 0} behind · ${item.mergeSha || item.reason || ''}`);
        row.append(name, state, detail);
        if (Array.isArray(item.conflictFiles) && item.conflictFiles.length) {
          row.append(h('p', {}, `Conflicts: ${item.conflictFiles.join(', ')}`));
        }
        if (item.canMerge && !item.protected && !/mobile/i.test(navigator.userAgent)) {
          const button = h('button', { type: 'button', class: 'project-branch-merge-action' }, t('project.branchMergeAction'));
          button.addEventListener('click', async () => {
            const accepted = window.confirm(t('project.branchMergeConfirm', { branch: item.branch, target: item.integrationLine }));
            if (!accepted) return;
            button.disabled = true;
            try {
              const result = await requestBranchMerge(projectName, item.taskId, item.worktreeId);
              if (result.status === 'approval_required') window.__requestAuthorConfirmation?.(result);
              await refresh();
            } finally { button.disabled = false; }
          });
          row.append(button);
        } else if (item.protected || (item.canMerge && /mobile/i.test(navigator.userAgent))) {
          const approval = h('button', { type: 'button', class: 'project-branch-merge-approval' }, t('project.branchMergeNeedsApproval'));
          approval.addEventListener('click', () => window.__requestAuthorConfirmation?.({ taskId: item.taskId, worktreeId: item.worktreeId, target: item.integrationLine }));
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
