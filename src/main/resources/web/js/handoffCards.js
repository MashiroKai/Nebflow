// handoffCards.js — Phase 3: HandoffToBot receipt card & Bot selection card renderers (pure leaf module).
import { escapeHtml } from './utils.js';
import state from './state.js';

export const HANDOFF_RECEIPT_SENTINEL = '___HANDOFF_RECEIPT_JSON___';

function renderLeafBotAvatar(bot, size = 36) {
  if (bot?.avatarUrl) {
    const img = document.createElement('img');
    img.className = 'bot-avatar-img';
    img.src = bot.avatarUrl;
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
  const bg = document.createElementNS(svgNS, 'circle');
  bg.setAttribute('cx', '5.5');
  bg.setAttribute('cy', '5.5');
  bg.setAttribute('r', '5.5');
  bg.setAttribute('fill', color);
  bg.setAttribute('fill-opacity', '0.16');
  svg.appendChild(bg);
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
  const avatarNode = renderLeafBotAvatar(
    { id: receipt.botId, name: receipt.botName, avatar: receipt.avatar, avatarUrl: receipt.avatarUrl },
    36
  );
  const botMeta = document.createElement('div');
  botMeta.className = 'nf-hr-bot-meta';
  const botNameEl = document.createElement('div');
  botNameEl.className = 'nf-hr-bot-name';
  botNameEl.textContent = receipt.botName || receipt.botId || 'Bot';
  const botSubEl = document.createElement('div');
  botSubEl.className = 'nf-hr-bot-sub';
  botSubEl.textContent = '任务已投递至目标 Bot 会话';
  botMeta.append(botNameEl, botSubEl);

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
          name: receipt.botName || 'Bot',
          sessionKind: 'bot',
          botId: receipt.botId || undefined
        });
      });
    }
    opts.onJump?.(receipt);
  });

  botRow.append(avatarNode, botMeta, jumpBtn);

  const body = document.createElement('div');
  body.className = 'nf-hr-body';
  const titleEl = document.createElement('div');
  titleEl.className = 'nf-hr-title';
  titleEl.textContent = receipt.taskTitle || '转交任务';
  body.appendChild(titleEl);
  if (receipt.taskDetail) {
    const detailEl = document.createElement('div');
    detailEl.className = 'nf-hr-detail';
    detailEl.textContent = receipt.taskDetail;
    body.appendChild(detailEl);
  }

  card.append(header, botRow, body);
  container.appendChild(card);
  return true;
}

export function renderBotSelectionCard(container, payload, opts = {}) {
  if (!container || !payload) return false;
  container.innerHTML = '';

  const bots = Array.isArray(payload.availableBots) ? payload.availableBots : [];

  const card = document.createElement('div');
  card.className = 'nf-bot-select-card';

  const header = document.createElement('div');
  header.className = 'nf-bs-header';
  header.innerHTML = `
    <span class="nf-bs-title">选择转交的目标 Bot</span>
    <span class="nf-bs-task">${escapeHtml(payload.taskTitle || '')}</span>
  `;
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
      const av = renderLeafBotAvatar(bot, 32);
      const info = document.createElement('div');
      info.className = 'nf-bs-info';
      const name = document.createElement('div');
      name.className = 'nf-bs-name';
      name.textContent = bot.name || bot.id || 'Bot';
      const intro = document.createElement('div');
      intro.className = 'nf-bs-intro';
      intro.textContent = bot.intro || '点击转交此任务';
      info.append(name, intro);
      const go = document.createElement('span');
      go.className = 'nf-bs-go';
      go.textContent = '选择';
      item.append(av, info, go);
      item.addEventListener('click', () => {
        if (typeof opts.onSelectBot === 'function') {
          opts.onSelectBot(bot, payload);
        } else if (state.activeSessionId) {
          void import('./ws.js').then(({ sendWs }) => {
            sendWs({
              type: 'userMessage',
              sessionId: state.activeSessionId,
              content: `请将刚才的任务「${payload.taskTitle || ''}」使用 HandoffToBot 转交给 Bot「${bot.name}」(targetBotId: ${bot.id})。`
            });
          });
        }
        item.classList.add('selected');
      });
      list.appendChild(item);
    });
  }
  card.appendChild(list);
  container.appendChild(card);
  return true;
}
