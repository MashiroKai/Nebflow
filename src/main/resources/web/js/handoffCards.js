// handoffCards.js — Phase 3: HandoffToBot receipt card & Bot selection card renderers (pure leaf module).
import { appendTextWithRefs } from './utils.js';
import { authHeaders } from './flowHelpers.js';
import state from './state.js';
import { createBotIdentityPill, resolveBotDisplayName } from './components/botIdentityPill.js';

function notifyToast(message, type = 'error') {
  void import('./modal.js').then(({ showToast }) => notifyToast(message, type)).catch(() => {});
}

export const HANDOFF_RECEIPT_SENTINEL = '___HANDOFF_RECEIPT_JSON___';

export function parseHandoffReceiptPayload(raw) {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed.startsWith(HANDOFF_RECEIPT_SENTINEL)) return null;
  try {
    const parsed = JSON.parse(trimmed.slice(HANDOFF_RECEIPT_SENTINEL.length));
    return parsed?.handoffReceipt || null;
  } catch {
    return null;
  }
}

export function parseBotSelectionPayload(raw) {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed.startsWith('{')) return null;
  try {
    const parsed = JSON.parse(trimmed);
    if (parsed?.status === 'selection_required' && Array.isArray(parsed.availableBots)) {
      return parsed;
    }
    return null;
  } catch {
    return null;
  }
}

export function renderHandoffReceiptCard(container, receipt, opts = {}) {
  if (!container || !receipt) return false;
  container.innerHTML = '';

  const card = document.createElement('div');
  card.className = 'nf-handoff-receipt-card';
  card.dataset.botId = receipt.botId || '';
  card.dataset.botSessionId = receipt.botSessionId || '';

  const header = document.createElement('div');
  header.className = 'nf-hr-header';
  const badge = document.createElement('span');
  badge.className = 'nf-hr-badge';
  badge.textContent = '已转交 Bot';
  header.appendChild(badge);
  if (receipt.deliveredAt) {
    const ts = document.createElement('span');
    ts.className = 'nf-hr-time';
    try {
      ts.textContent = new Date(receipt.deliveredAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    } catch {
      ts.textContent = '';
    }
    header.appendChild(ts);
  }

  const botRow = document.createElement('div');
  botRow.className = 'nf-hr-bot-row';
  const botPill = createBotIdentityPill({
    botId: receipt.botId || '',
    fallbackName: receipt.botName || receipt.botId || 'Bot',
    fallbackAvatar: receipt.avatar || null,
    fallbackAvatarUrl: receipt.avatarUrl || '',
    size: 28,
    className: 'nf-hr-bot-pill',
  });
  const botMeta = document.createElement('div');
  botMeta.className = 'nf-hr-bot-meta';
  const botSubEl = document.createElement('div');
  botSubEl.className = 'nf-hr-bot-sub';
  botSubEl.textContent = '任务已投递至目标 Bot 会话';
  botMeta.append(botPill, botSubEl);

  const jumpBtn = document.createElement('button');
  jumpBtn.type = 'button';
  jumpBtn.className = 'nf-hr-jump-btn';
  jumpBtn.textContent = '前往会话 →';
  jumpBtn.addEventListener('click', (e) => {
    e.stopPropagation();
    const targetSid = receipt.botSessionId || (receipt.botId ? `bot-sess-${receipt.botId}` : '');
    if (targetSid) {
      void import('./botMode.js').then(({ openSessionInMainWindow }) => {
        openSessionInMainWindow({
          id: targetSid,
          name: resolveBotDisplayName(receipt.botId, receipt.botName || 'Bot'),
          sessionKind: 'bot',
          botId: receipt.botId || undefined
        });
      });
    }
    opts.onJump?.(receipt);
  });

  botRow.append(botMeta, jumpBtn);

  const body = document.createElement('div');
  body.className = 'nf-hr-body';
  const titleEl = document.createElement('div');
  titleEl.className = 'nf-hr-title';
  appendTextWithRefs(titleEl, receipt.taskTitle || '转交任务');
  body.appendChild(titleEl);
  if (receipt.taskDetail) {
    const detailEl = document.createElement('div');
    detailEl.className = 'nf-hr-detail';
    appendTextWithRefs(detailEl, receipt.taskDetail);
    body.appendChild(detailEl);
  }

  card.append(header, botRow, body);
  container.appendChild(card);
  return true;
}

function applySelectionConsumedState(card, selectedBotId, selectedLabel = '已转交') {
  delete card.dataset.submitting;
  card.dataset.consumed = '1';
  card.classList.remove('is-submitting');
  card.classList.add('is-consumed');
  const buttons = card.querySelectorAll('.nf-bs-item');
  buttons.forEach((btn) => {
    btn.disabled = true;
    btn.setAttribute('aria-disabled', 'true');
    btn.classList.remove('is-submitting');
    const goEl = btn.querySelector('.nf-bs-go');
    if (selectedBotId && btn.dataset.botId === selectedBotId) {
      btn.classList.add('selected');
      btn.classList.remove('is-disabled');
      if (goEl) goEl.textContent = selectedLabel;
    } else {
      btn.classList.remove('selected');
      btn.classList.add('is-disabled');
      if (goEl) goEl.textContent = '选择';
    }
  });
}

function unlockSelectionCard(card) {
  delete card.dataset.submitting;
  card.classList.remove('is-submitting');
  const buttons = card.querySelectorAll('.nf-bs-item');
  buttons.forEach((btn) => {
    btn.disabled = false;
    btn.removeAttribute('aria-disabled');
    btn.classList.remove('is-submitting', 'is-disabled');
    const goEl = btn.querySelector('.nf-bs-go');
    if (goEl) goEl.textContent = '选择';
  });
}

export function renderBotSelectionCard(container, payload, opts = {}) {
  if (!container || !payload) return false;
  container.innerHTML = '';

  const bots = Array.isArray(payload.availableBots) ? payload.availableBots : [];

  const card = document.createElement('div');
  card.className = 'nf-bot-select-card';
  if (payload.handoffId) card.dataset.handoffId = payload.handoffId;

  const header = document.createElement('div');
  header.className = 'nf-bs-header';
  const titleEl = document.createElement('span');
  titleEl.className = 'nf-bs-title';
  titleEl.textContent = '选择转交的目标 Bot';
  const taskEl = document.createElement('span');
  taskEl.className = 'nf-bs-task';
  appendTextWithRefs(taskEl, payload.taskTitle || '');
  header.append(titleEl, taskEl);
  card.appendChild(header);

  const list = document.createElement('div');
  list.className = 'nf-bs-list';
  if (!bots.length) {
    const empty = document.createElement('div');
    empty.className = 'nf-bs-empty';
    empty.textContent = '暂无可用 Bot，请先在联系人中创建 Bot';
    list.appendChild(empty);
  } else {
    bots.forEach((bot) => {
      const item = document.createElement('button');
      item.type = 'button';
      item.className = 'nf-bs-item';
      item.dataset.botId = bot.id || '';
      const info = document.createElement('div');
      info.className = 'nf-bs-info';
      const pill = createBotIdentityPill({
        botId: bot.id || '',
        fallbackName: bot.name || bot.id || 'Bot',
        fallbackAvatar: bot.avatar || null,
        fallbackAvatarUrl: bot.avatarUrl || '',
        size: 24,
        className: 'nf-bs-bot-pill',
      });
      const intro = document.createElement('div');
      intro.className = 'nf-bs-intro';
      appendTextWithRefs(intro, bot.intro || '点击转交此任务');
      info.append(pill, intro);
      const go = document.createElement('span');
      go.className = 'nf-bs-go';
      go.textContent = '选择';
      item.append(info, go);
      item.addEventListener('click', async (e) => {
        if (e.target instanceof Element && e.target.closest('.msg-token-chip, .delegate-ref-chip')) {
          return;
        }
        if (card.dataset.submitting === '1' || card.dataset.consumed === '1' || item.disabled) {
          return;
        }

        // 即时锁定整张卡片（防双击/连点重复转交）
        card.dataset.submitting = '1';
        card.classList.add('is-submitting');
        card.querySelectorAll('.nf-bs-item').forEach((btn) => {
          btn.disabled = true;
          btn.setAttribute('aria-disabled', 'true');
        });
        item.classList.add('is-submitting');
        go.textContent = '转交中…';

        if (typeof opts.onSelectBot === 'function') {
          try {
            await opts.onSelectBot(bot, payload);
            applySelectionConsumedState(card, bot.id, '已转交');
          } catch (err) {
            if (err && err.code === 'already_consumed') {
              applySelectionConsumedState(card, err.selectedBotId || bot.id, '已转交');
              notifyToast('该转交请求已处理，无需重复提交', 'info');
            } else {
              unlockSelectionCard(card);
              notifyToast((err && err.message) || '转交失败，请重试', 'error');
            }
          }
          return;
        }

        const sessionId =
          opts.sessionId ||
          card.closest('[data-session-id]')?.dataset?.sessionId ||
          state.activeSessionId ||
          '';
        if (!sessionId) {
          unlockSelectionCard(card);
          notifyToast('当前会话不存在，无法转交', 'error');
          return;
        }

        try {
          const res = await fetch('/api/sessions/' + encodeURIComponent(sessionId) + '/handoff/select', {
            method: 'POST',
            headers: {
              'Content-Type': 'application/json',
              ...authHeaders()
            },
            body: JSON.stringify({
              handoffId: payload.handoffId || '',
              targetBotId: bot.id || '',
              targetBotName: bot.name || '',
              taskTitle: payload.taskTitle || '',
              taskDetail: payload.taskDetail || '',
              contextRefs: Array.isArray(payload.contextRefs) ? payload.contextRefs : []
            })
          });
          const data = await res.json().catch(() => ({}));
          if (res.ok) {
            const chosenId = data.selectedBotId || bot.id || '';
            applySelectionConsumedState(card, chosenId, '已转交');
            if (data.receipt) {
              if (typeof opts.onDelivered === 'function') {
                opts.onDelivered(data.receipt);
              } else {
                const hostRow = card.closest('.row.card-content');
                if (hostRow && hostRow.parentNode && !hostRow.nextElementSibling?.querySelector('.nf-handoff-receipt-card')) {
                  const receiptRow = document.createElement('div');
                  receiptRow.className = 'row card-content';
                  const receiptHost = document.createElement('div');
                  receiptRow.appendChild(receiptHost);
                  hostRow.after(receiptRow);
                  renderHandoffReceiptCard(receiptHost, data.receipt);
                }
              }
            }
          } else if (res.status === 409) {
            applySelectionConsumedState(card, data.selectedBotId || bot.id || '', '已转交');
            notifyToast('该转交请求已处理，无需重复提交', 'info');
          } else {
            unlockSelectionCard(card);
            notifyToast(data.error || ('转交失败 (' + res.status + ')'), 'error');
          }
        } catch (err) {
          unlockSelectionCard(card);
          notifyToast((err && err.message) || '网络错误，转交失败', 'error');
        }
      });
      list.appendChild(item);
    });
  }
  card.appendChild(list);

  const isAlreadyConsumed =
    payload.consumed === true ||
    payload.status === 'consumed' ||
    (typeof payload.selectedBotId === 'string' && payload.selectedBotId.length > 0);
  if (isAlreadyConsumed) {
    applySelectionConsumedState(card, payload.selectedBotId || '', '已转交');
  }

  container.appendChild(card);
  return true;
}
