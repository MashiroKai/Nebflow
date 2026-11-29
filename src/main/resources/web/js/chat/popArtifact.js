// chat.js 拆分(FE组件化批次三 2026-09-27):pop-artifact 三件套 可复用模块(行为保持)。
import { escapeHtml, localizeToolLabel, localizeToolSummary } from '../utils.js';
// Pop 族合流（A 侧 pop-upgrade 批单源化，chat.js:98 同口径）：判据与开面**唯一**
// 真源 = ./popArtifacts.js——本模块曾自带第二份拷贝且已漂移（数组/对象 filePath
// 在 .split 上崩）；跨机 Pop 批（2026-11-29）起收敛为 re-export，禁第二份实现。
import { popArtifactFromInput, openPopArtifact } from '../popArtifacts.js';

export { popArtifactFromInput, openPopArtifact };

/** Render a Pop tool card onto an existing card element.
 *  Shared between live renderTool and history restoreFromBackendHistory.
 *  Returns true if the card was handled (Pop tool), false otherwise. */
export function applyPopCard(card, label, summary, inputJson, isError) {
  const _toolName = label ? label.split('(')[0].split('\n')[0].trim() : '';
  if (_toolName !== 'Pop' || !inputJson) return false;

  const icon = isError
    ? '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="#f44336" stroke-width="3"><path d="M18 6L6 18M6 6l12 12"/></svg>'
    : '<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="#4caf50" stroke-width="3"><polyline points="20 6 9 17 4 12"/></svg>';
  const art = popArtifactFromInput(label, inputJson);
  const popFilePath = art ? art.filePath : '';
  const popTitle = art ? art.title : '';
  const popFileName = popFilePath.split('/').pop() || popFilePath;
  const popLocalLabel = localizeToolLabel(label);
  const popLocalSummary = localizeToolSummary(summary, label);
  const popLabelParts = popLocalLabel.split('\n', 2);
  const rainbowName = '<span class="pop-rainbow-name">' + escapeHtml(popTitle || popFileName) + '</span>';
  const summaryHtml = escapeHtml(popLocalSummary).replace(escapeHtml(popFileName), rainbowName);
  const labelHtml = escapeHtml(popLabelParts[0]) + ' &mdash; ' + summaryHtml
    + (popLabelParts.length > 1 ? '<br><span class="tool-detail">' + escapeHtml(popLabelParts[1]) + '</span>' : '');
  card.classList.add('pop-tool-card');
  card.innerHTML = '<span class="icon ' + (isError ? 'err' : 'ok') + '">' + icon + '</span>' +
    '<div class="content"><div class="label">' + labelHtml + '</div></div>';
  if (popFilePath) {
    // 跨机 Pop 批：远端引用对象（art.device 在场）把来源身份交给唯一开面 ——
    // 此入口没有 pickup 路径，占位页签以来源路径为身份，应答后由
    // openOptimisticFile 的落点修正贴齐 pickup 身份。
    card.addEventListener('click', () => {
      if (art.device) openPopArtifact(popFilePath, popTitle, art.device, popFilePath);
      else openPopArtifact(popFilePath, popTitle);
    });
  }
  return true;
}
