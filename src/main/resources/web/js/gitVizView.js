// gitVizView.js — Git 候选 / 证据视图（收敛至统一交付状态机，共用同一申请对象）
import {
  getDeliveryState,
  mountProjectDeliveryPanel,
  openDeliveryGitView,
  renderCandidateEvidenceCards,
} from './changeQueuePanel.js';

/**
 * 打开（或复用）projects 页签内的候选 / 证据视图（与项目面板共用同一申请对象）。
 * @param {HTMLElement} pane
 * @param {string} projectName
 * @param {{changeId?: string, fromCard?: HTMLElement|null, onBack?: (() => void)|null}} [opts]
 */
export async function openGitViz(pane, projectName, opts = {}) {
  if (!pane) return;
  const host = pane.querySelector('.cq-top-host');
  if (host || getDeliveryState(pane)) {
    openDeliveryGitView(pane, projectName, opts.changeId);
    return;
  }
  const store = mountProjectDeliveryPanel(pane, {
    projectName,
    initialTab: 'git',
    initialChangeId: opts.changeId,
  });
  if (!store) {
    const fallback = document.createElement('div');
    fallback.className = 'cq-view';
    renderCandidateEvidenceCards(fallback, {
      projectName,
      evidenceTab: 'scenario',
      selectedId: opts.changeId || '',
      changes: [],
      cleanupPlan: null,
      busyAction: false,
      notice: '',
    });
    pane.textContent = '';
    pane.appendChild(fallback);
  }
}

/** 重渲候选 / 证据视图（保持同一申请对象）。 */
export async function rerenderGitVizPane(pane) {
  const store = getDeliveryState(pane);
  if (!store) return;
  await store.loadData();
}

/** 帧消费者注销器（保留导出签名兼容调用方）。 */
export const disposeGitVizAskFrames = () => {};
