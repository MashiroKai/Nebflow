// handoffCards.js — Phase 3: HandoffToBot receipt card & Bot selection card renderers (pure leaf module).
import { appendTextWithRefs, resolveBotAvatarSrc } from './utils.js';
import { authHeaders } from './flowHelpers.js';
import state from './state.js';
import { createBotIdentityPill, resolveBotDisplayName } from './components/botIdentityPill.js';

function notifyToast(message, type = 'error') {
  void import('./modal.js').then(({ showToast }) => notifyToast(message, type)).catch(() => {});
}

export const HANDOFF_RECEIPT_SENTINEL = '___HANDOFF_RECEIPT_JSON___';

function renderLeafBotAvatar(bot, size = 36) {
  const src = resolveBotAvatarSrc(bot);
  if (src) {
    const img = document.createElement('img');
    img.className = 'bot-avatar-img';
    img.src = src;
    img.alt = bot.name || 'Bot';
    img.width = size;
    img.height = size;
    img.style.width = `${size}px`;
    img.style.height = `${size}px`;
    img.style.borderRadius = '50%';
    img.style.objectFit = 'cover';
    img.style.aspectRatio = '1 / 1';
    img.style.display = 'block';
    img.style.flexShrink = '0';
    return img;
  }
  const color = bot?.avatar?.color || '#6366f1';
  const pattern = Array.isArray(bot?.avatar?.pattern) && bot.avatar.pattern.length === 7
    ? bot.avatar.pattern
    : ['0002000', '0022200', '0222220', '2212122', '2223222', '0222220', '0300030'];
  // 多色：digit '1'..'9' → palette[N-1]（[0]=墨色）；旧单色（无 palette）→ color。
  const pal = Array.isArray(bot?.avatar?.palette)
    ? bot.avatar.palette.filter((c) => typeof c === 'string' && c.trim()).slice(0, 9)
    : [];
  const fillOf = (ch) => (pal.length ? pal[Number(ch) - 1] || color : color);
  const svgNS = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(svgNS, 'svg');
  svg.setAttribute('viewBox', '0 0 11 11');
  svg.setAttribute('width', String(size));
  svg.setAttribute('height', String(size));
  svg.setAttribute('class', 'bot-avatar-svg');
  for (let y = 0; y < 7; y++) {
    const row = pattern[y] || '';
    for (let x = 0; x < 7; x++) {
      const ch = row[x];
      if (ch >= '1' && ch <= '9') {
        const px = document.createElementNS(svgNS, 'rect');
        px.setAttribute('x', String(x + 2));
        px.setAttribute('y', String(y + 2));
        px.setAttribute('width', '1');
        px.setAttribute('height', '1');
        px.setAttribute('rx', '0.18');
        px.setAttribute('fill', fillOf(ch));
        svg.appendChild(px);
      }
    }
  }
  return svg;
}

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

function renderTargetInitialAvatar(label, kind, size = 36) {
  const span = document.createElement('span');
  span.className = `nf-hr-avatar-fallback kind-${kind}`;
  span.style.width = `${size}px`;
  span.style.height = `${size}px`;
  span.style.fontSize = `${Math.max(12, Math.round(size * 0.44))}px`;
  const ch = String(label || kind || 'T').trim().charAt(0).toUpperCase() || 'T';
  span.textContent = ch;
  span.setAttribute('aria-hidden', 'true');
  return span;
}

function renderUnifiedTargetAvatar(receipt, kind, displayName, size = 36) {
  if (kind === 'bot') {
    return renderLeafBotAvatar(
      { id: receipt.botId || receipt.targetId, name: displayName, avatar: receipt.avatar, avatarUrl: receipt.avatarUrl },
      size
    );
  }
  if (kind === 'friend' && receipt.avatarUrl) {
    const img = document.createElement('img');
    img.className = 'bot-avatar-img nf-hr-friend-avatar';
    img.src = receipt.avatarUrl;
    img.alt = displayName;
    img.width = size;
    img.height = size;
    img.style.width = `${size}px`;
    img.style.height = `${size}px`;
    img.style.borderRadius = '50%';
    img.style.objectFit = 'cover';
    img.style.aspectRatio = '1 / 1';
    img.style.display = 'block';
    img.style.flexShrink = '0';
    img.addEventListener('error', () => {
      img.replaceWith(renderTargetInitialAvatar(displayName, 'friend', size));
    }, { once: true });
    return img;
  }
  return renderTargetInitialAvatar(displayName, kind, size);
}

export function renderHandoffReceiptCard(container, receipt, opts = {}) {
  if (!container || !receipt) return false;
  container.innerHTML = '';

  const kind = receipt.targetKind || (receipt.botId || receipt.botSessionId ? 'bot' : 'bot');
  const targetId = receipt.targetId || receipt.botId || '';
  const targetName = receipt.targetName || receipt.botName || targetId || (kind === 'bot' ? 'Bot' : kind === 'group' ? '群聊' : kind === 'device' ? '设备' : '好友');
  const targetSessionId = receipt.targetSessionId || receipt.botSessionId || (kind === 'bot' && targetId ? `bot-sess-${targetId}` : '');

  const card = document.createElement('div');
  card.className = 'nf-handoff-receipt-card';
  card.dataset.targetKind = kind;
  card.dataset.targetId = targetId;
  card.dataset.botId = receipt.botId || (kind === 'bot' ? targetId : '');
  card.dataset.botSessionId = targetSessionId;

  const badgeLabels = {
    bot: '已转交 Bot',
    friend: '已发送给好友',
    group: '已发送到群聊',
    device: '已发送到设备',
  };
  const subLabels = {
    bot: '任务已投递至目标 Bot 会话',
    friend: receipt.targetSubtitle ? `@${receipt.targetSubtitle} · 消息已送达` : '消息已送达好友会话',
    group: '消息已送达群聊会话',
    device: receipt.targetSubtitle ? `${receipt.targetSubtitle} · 设备通道` : '消息已送达设备面板',
  };

  const header = document.createElement('div');
  header.className = 'nf-hr-header';
  const badge = document.createElement('span');
  badge.className = 'nf-hr-badge';
  badge.dataset.targetKind = kind;
  badge.textContent = badgeLabels[kind] || badgeLabels.bot;
  header.appendChild(badge);
  if (Number(receipt.attachmentsCount) > 0) {
    const attPill = document.createElement('span');
    attPill.className = 'nf-hr-attach-pill';
    attPill.textContent = `${receipt.attachmentsCount} 个附件`;
    header.appendChild(attPill);
  }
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
  const botMeta = document.createElement('div');
  botMeta.className = 'nf-hr-bot-meta';
  const botSubEl = document.createElement('div');
  botSubEl.className = 'nf-hr-bot-sub';
  botSubEl.textContent = subLabels[kind] || subLabels.bot;
  if (kind === 'bot') {
    const botPill = createBotIdentityPill({
      botId: targetId || receipt.botId || '',
      fallbackName: targetName,
      fallbackAvatar: receipt.avatar || null,
      fallbackAvatarUrl: receipt.avatarUrl || '',
      size: 28,
      className: 'nf-hr-bot-pill',
    });
    botMeta.append(botPill, botSubEl);
    botRow.append(botMeta);
  } else {
    const avatarNode = renderUnifiedTargetAvatar(receipt, kind, targetName, 36);
    const botNameEl = document.createElement('div');
    botNameEl.className = 'nf-hr-bot-name';
    botNameEl.textContent = targetName;
    botMeta.append(botNameEl, botSubEl);
    botRow.append(avatarNode, botMeta);
  }

  if (kind === 'bot' || kind === 'friend' || kind === 'group') {
    const jumpBtn = document.createElement('button');
    jumpBtn.type = 'button';
    jumpBtn.className = 'nf-hr-jump-btn';
    jumpBtn.textContent = kind === 'bot' ? '前往会话 →' : kind === 'group' ? '打开群聊 →' : '打开对话 →';
    jumpBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      if (kind === 'bot' && targetSessionId) {
        void import('./botMode.js').then(({ openSessionInMainWindow }) => {
          openSessionInMainWindow({
            id: targetSessionId,
            name: targetName,
            sessionKind: 'bot',
            botId: targetId || undefined,
          });
        });
      } else if (kind === 'friend' && targetId) {
        void import('./messages.js').then(({ openChatWithFriend }) => {
          openChatWithFriend?.({
            userId: targetId,
            displayName: targetName,
            username: receipt.targetSubtitle || '',
            avatarUrl: receipt.avatarUrl || '',
          });
        }).catch(() => {});
      } else if (kind === 'group' && targetId) {
        void import('./messages.js').then(({ openConversation }) => {
          openConversation?.(targetId, null);
        }).catch(() => {});
      }
      opts.onJump?.(receipt);
    });
    botRow.appendChild(jumpBtn);
  }

  const body = document.createElement('div');
  body.className = 'nf-hr-body';
  if (kind === 'bot') {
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
  } else {
    const msgText = receipt.message || receipt.taskDetail || '';
    if (msgText) {
      const detailEl = document.createElement('div');
      detailEl.className = 'nf-hr-detail';
      appendTextWithRefs(detailEl, msgText);
      body.appendChild(detailEl);
    } else if (receipt.taskTitle) {
      const titleEl = document.createElement('div');
      titleEl.className = 'nf-hr-title';
      appendTextWithRefs(titleEl, receipt.taskTitle);
      body.appendChild(titleEl);
    }
    if (Array.isArray(receipt.attachmentNames) && receipt.attachmentNames.length > 0) {
      const attEl = document.createElement('div');
      attEl.className = 'nf-hr-attach-list';
      attEl.textContent = '附件：' + receipt.attachmentNames.join('、');
      body.appendChild(attEl);
    }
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

/**
 * 解析接收方收到的转交注入文本（兼容历史 `来自会话转交（<sid>）...` 格式）。
 * @param {string} raw
 * @param {string} [source]
 * @returns {{sourceSessionId: string, taskTitle: string, taskDetail: string, contextRefsText: string} | null}
 */
export function parseIncomingHandoffText(raw, source = '') {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;
  const headMatch = trimmed.match(/^来自会话转交（([^）]*)）(?:\r?\n)+([\s\S]*)$/);
  if (!headMatch && source !== 'handoff') return null;

  const sourceSessionId = headMatch ? headMatch[1].trim() : '';
  const body = headMatch ? headMatch[2].trim() : trimmed;
  const titleMatch = body.match(/^【任务】([^\r\n]+)/m);
  const taskTitle = titleMatch ? titleMatch[1].trim() : '会话转交';

  const detailMatch = body.match(/^[·•]\s*详情：([\s\S]*?)(?=\r?\n[·•]\s*上下文引用：|$)/m);
  const refsMatch = body.match(/^[·•]\s*上下文引用：([\s\S]+)$/m);
  let taskDetail = detailMatch ? detailMatch[1].trim() : '';
  if (!taskDetail) {
    taskDetail = titleMatch
      ? body.replace(/^【任务】[^\r\n]+(?:\r?\n)?/, '').replace(/^[·•]\s*上下文引用：[\s\S]+$/m, '').trim()
      : body;
  }
  const contextRefsText = refsMatch ? refsMatch[1].trim() : '';
  return { sourceSessionId, taskTitle, taskDetail, contextRefsText };
}

function findSessionById(sid) {
  if (!sid) return null;
  if (Array.isArray(state.sessions)) {
    return state.sessions.find((s) => s && s.id === sid) || null;
  }
  return state.sessions?.[sid] || null;
}

function resolveIncomingSourceMeta(sourceSessionId) {
  const sid = String(sourceSessionId || '').trim();
  if (!sid || sid === 'root' || sid === 'main') {
    const defaultBot = Array.isArray(state.bots)
      ? state.bots.find((b) => b && (b.isDefault || b.sessionId === 'main' || b.id === 'main'))
      : null;
    const mainSess = findSessionById('main');
    const rawName = (defaultBot && typeof defaultBot.name === 'string' && defaultBot.name.trim())
      || (mainSess && typeof mainSess.name === 'string' && mainSess.name.trim())
      || '';
    const botName = rawName || '默认 Bot';
    const badge = botName === '默认 Bot' ? 'B' : (botName.charAt(0).toUpperCase() || 'B');
    return { label: `来自 ${botName}`, badge, navigable: true, targetId: 'main', kind: 'bot' };
  }
  if (sid.startsWith('temp-')) {
    const known = findSessionById(sid);
    return {
      label: known?.name ? `来自 ${known.name}` : '来自临时会话',
      badge: '临',
      navigable: true,
      targetId: sid,
      kind: 'temp',
    };
  }
  if (sid.startsWith('ask-')) {
    return { label: '来自文件问答', badge: '问', navigable: false, targetId: '', kind: 'ask' };
  }
  if (sid.startsWith('bot-sess-') || sid.startsWith('bot-')) {
    const known = findSessionById(sid);
    return {
      label: known?.name ? `来自 ${known.name}` : '来自 Bot',
      badge: 'B',
      navigable: true,
      targetId: sid,
      kind: 'bot',
    };
  }
  const shortSid = sid.length > 12 ? sid.slice(0, 12) + '…' : sid;
  return { label: `来自会话 ${shortSid}`, badge: '转', navigable: true, targetId: sid, kind: 'session' };
}

/**
 * 渲染接收方轻量转交小卡片（紧凑、可展开详情、支持跳回来源会话）。
 * @param {HTMLElement} container
 * @param {{sourceSessionId: string, taskTitle: string, taskDetail: string, contextRefsText?: string}} parsed
 * @param {{timestamp?: number|string, onJump?: Function}} [opts]
 * @returns {boolean}
 */
export function renderIncomingHandoffMiniCard(container, parsed, opts = {}) {
  if (!container || !parsed) return false;
  container.innerHTML = '';

  const srcMeta = resolveIncomingSourceMeta(parsed.sourceSessionId);
  const card = document.createElement('div');
  card.className = 'nf-handoff-mini-card';
  card.dataset.sourceSessionId = parsed.sourceSessionId || '';
  card.dataset.expanded = '0';
  card.setAttribute('role', 'button');
  card.setAttribute('tabindex', '0');
  card.setAttribute('aria-expanded', 'false');

  const head = document.createElement('div');
  head.className = 'nf-hm-head';

  const sourceWrap = document.createElement('span');
  sourceWrap.className = 'nf-hm-source';
  const dot = document.createElement('span');
  dot.className = `nf-hm-dot kind-${srcMeta.kind}`;
  dot.textContent = srcMeta.badge;
  dot.setAttribute('aria-hidden', 'true');
  const sourceLabel = document.createElement('span');
  sourceLabel.className = 'nf-hm-source-label';
  sourceLabel.textContent = srcMeta.label;
  sourceWrap.append(dot, sourceLabel);
  head.appendChild(sourceWrap);

  const actions = document.createElement('span');
  actions.className = 'nf-hm-actions';

  if (opts.timestamp) {
    const ts = document.createElement('span');
    ts.className = 'nf-hm-time';
    try {
      const d = new Date(opts.timestamp);
      if (!Number.isNaN(d.getTime())) {
        ts.textContent = d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
      }
    } catch { /* ignore */ }
    if (ts.textContent) actions.appendChild(ts);
  }

  if (srcMeta.navigable && srcMeta.targetId) {
    const jumpBtn = document.createElement('button');
    jumpBtn.type = 'button';
    jumpBtn.className = 'nf-hm-jump-btn';
    jumpBtn.textContent = '来源 →';
    jumpBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      void import('./botMode.js').then(({ openSessionInMainWindow }) => {
        openSessionInMainWindow({
          id: srcMeta.targetId,
          name: srcMeta.label.replace(/^来自\s*/, '') || '会话',
          sessionKind: srcMeta.kind === 'bot' ? 'bot' : srcMeta.kind === 'temp' ? 'temp' : undefined,
        });
      }).catch(() => {});
      opts.onJump?.(parsed);
    });
    actions.appendChild(jumpBtn);
  }

  const toggleEl = document.createElement('span');
  toggleEl.className = 'nf-hm-toggle';
  toggleEl.textContent = '展开';
  actions.appendChild(toggleEl);
  head.appendChild(actions);

  const body = document.createElement('div');
  body.className = 'nf-hm-body';

  const titleEl = document.createElement('div');
  titleEl.className = 'nf-hm-title';
  appendTextWithRefs(titleEl, parsed.taskTitle || '会话转交');
  body.appendChild(titleEl);

  let summaryEl = null;
  let fullEl = null;
  if (parsed.taskDetail || parsed.contextRefsText) {
    summaryEl = document.createElement('div');
    summaryEl.className = 'nf-hm-summary';
    summaryEl.textContent = parsed.taskDetail || parsed.contextRefsText;
    body.appendChild(summaryEl);

    fullEl = document.createElement('div');
    fullEl.className = 'nf-hm-full';
    fullEl.hidden = true;
    if (parsed.taskDetail) {
      const fullDetail = document.createElement('div');
      fullDetail.className = 'nf-hm-full-detail';
      appendTextWithRefs(fullDetail, parsed.taskDetail);
      fullEl.appendChild(fullDetail);
    }
    if (parsed.contextRefsText) {
      const refsEl = document.createElement('div');
      refsEl.className = 'nf-hm-refs';
      refsEl.textContent = '上下文引用：' + parsed.contextRefsText;
      fullEl.appendChild(refsEl);
    }
    body.appendChild(fullEl);
  } else {
    toggleEl.style.display = 'none';
  }

  const toggleExpand = () => {
    if (!fullEl) return;
    const next = card.dataset.expanded !== '1';
    card.dataset.expanded = next ? '1' : '0';
    card.classList.toggle('is-expanded', next);
    card.setAttribute('aria-expanded', next ? 'true' : 'false');
    fullEl.hidden = !next;
    if (summaryEl) summaryEl.hidden = next;
    toggleEl.textContent = next ? '收起' : '展开';
  };

  card.addEventListener('click', toggleExpand);
  card.addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      toggleExpand();
    }
  });

  card.append(head, body);
  container.appendChild(card);
  return true;
}
