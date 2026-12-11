// composerBotChips.js — 输入框内 `@bot` 紧凑芯片（Bot 头像 + Bot 名字 + 整块退格删除）.
//
// 设计原则：
//   · 保持 `<textarea id="input">` 为唯一文本/光标/IME/草稿真源（不碰 `0781a90fe` 组字期
//     与移动端软键盘稳定性红线）；
//   · 在 `#input-wrap` 内 `#composer-bot-chips` 实时同步当前输入的 `@<BotName>` 芯片；
//   · 支持退格删除整块（Backspace 落在 `@BotName` 或 `@BotName ` 末尾时整块删净）与
//     点击芯片 `×` 移除，粘贴/纯文本回退天然零损耗。

import {
  createBotMentionAvatarElement,
  createDeviceMentionIconElement,
  createFriendMentionAvatarElement,
  createGroupMentionAvatarElement,
  getMentionTargetsSnapshot,
} from './botComplete.js';

const BOT_BOUNDARY_RE = /[\s,，。；;：:！!？?、)）\]】}'"]/;

/**
 * 在 `text` 的 `at`（必须是 `@`）位置按最长名称匹配已知 Bot。
 * @param {string} text
 * @param {number} at
 * @param {Array<{id?: string, name: string}>} bots
 * @returns {{bot: any, len: number} | null}
 */
export function matchBotMentionAt(text, at, bots) {
  if (!text || text[at] !== '@' || !Array.isArray(bots) || bots.length === 0) return null;
  const after = text.slice(at + 1);
  let bestBot = null;
  let bestLen = 0;
  for (const b of bots) {
    const name = b && typeof b.name === 'string' ? b.name : '';
    if (!name || after.length < name.length) continue;
    if (after.slice(0, name.length).toLowerCase() !== name.toLowerCase()) continue;
    const tail = after.slice(name.length);
    if (tail && !BOT_BOUNDARY_RE.test(tail[0])) continue;
    if (name.length > bestLen) {
      bestLen = name.length;
      bestBot = b;
    }
  }
  return bestBot ? { bot: bestBot, len: bestLen } : null;
}

/**
 * 提取文本中全部有效 `@<BotName>` 出现位置。
 * @param {string} text
 * @param {Array<{id?: string, name: string}>} [bots]
 * @returns {Array<{start: number, end: number, bot: any}>}
 */
export function extractBotMentions(text, bots = getMentionTargetsSnapshot()) {
  if (typeof text !== 'string' || !text || !Array.isArray(bots) || bots.length === 0) return [];
  /** @type {Array<{start: number, end: number, bot: any}>} */
  const hits = [];
  let i = 0;
  while (i < text.length) {
    const at = text.indexOf('@', i);
    if (at < 0) break;
    const prev = at > 0 ? text[at - 1] : ' ';
    if (!/[a-zA-Z0-9]/.test(prev)) {
      const m = matchBotMentionAt(text, at, bots);
      if (m) {
        const end = at + 1 + m.len;
        hits.push({ start: at, end, bot: m.bot });
        i = end;
        continue;
      }
    }
    i = at + 1;
  }
  return hits;
}

/**
 * 查找紧邻光标 `caret` 左侧的 `@<BotName>`（允许末尾带一个空格），用于整块退格删除。
 * @param {string} text
 * @param {number} caret
 * @param {Array<{id?: string, name: string}>} [bots]
 * @returns {{start: number, end: number, bot: any} | null}
 */
export function findBotMentionEndingAt(text, caret, bots = getMentionTargetsSnapshot()) {
  if (typeof text !== 'string' || caret <= 1) return null;
  const hits = extractBotMentions(text, bots);
  for (const h of hits) {
    if (h.end === caret) return h;
    if (h.end + 1 === caret && text[h.end] === ' ') {
      return { start: h.start, end: caret, bot: h.bot };
    }
  }
  return null;
}

/**
 * 从 `input.value` 中移除指定 Bot 的所有 `@<BotName>` 引用（含紧随的单个空格）。
 * @param {HTMLTextAreaElement} input
 * @param {any} bot
 */
function removeBotMentionFromInput(input, bot) {
  if (!input || !bot || !bot.name) return;
  const text = input.value || '';
  const bots = getMentionTargetsSnapshot();
  const hits = extractBotMentions(text, bots).filter(
    (h) => (bot.id && h.bot.id === bot.id && (!bot.kind || !h.bot.kind || bot.kind === h.bot.kind)) || h.bot.name.toLowerCase() === String(bot.name).toLowerCase()
  );
  if (hits.length === 0) return;
  let next = '';
  let cursor = 0;
  for (const h of hits) {
    next += text.slice(cursor, h.start);
    let end = h.end;
    if (text[end] === ' ') end++;
    else if (next.endsWith(' ') && (end >= text.length || text[end] === ' ')) {
      // keep single spacing tidy
    }
    cursor = end;
  }
  next += text.slice(cursor);
  // Collapse leading/double spaces left behind when removing a mention
  next = next.replace(/^\s+/, '').replace(/ {2,}/g, ' ');
  input.value = next;
  input.style.height = 'auto';
  input.style.height = Math.min(input.scrollHeight, 200) + 'px';
  try {
    input.focus();
    const pos = input.value.length;
    input.setSelectionRange(pos, pos);
  } catch (_) { /* ignore non-text */ }
  input.dispatchEvent(new Event('input', { bubbles: true }));
}

/**
 * 同步 `#composer-bot-chips` 里的 Bot 头像 + 名字芯片。
 * @param {HTMLTextAreaElement | null | undefined} input
 * @param {Array<any>} [bots]
 */
export function syncComposerBotChips(input, bots = getMentionTargetsSnapshot()) {
  if (!input) return;
  const wrap = input.closest('#input-wrap');
  const host = wrap ? wrap.querySelector('#composer-bot-chips') : document.getElementById('composer-bot-chips');
  if (!host) return;
  const hits = extractBotMentions(input.value || '', bots);
  if (hits.length === 0) {
    host.removeAttribute('data-render-key');
    if (host.childElementCount > 0) host.textContent = '';
    return;
  }
  /** @type {Array<any>} */
  const unique = [];
  const seen = new Set();
  for (const h of hits) {
    const kind = h.bot.kind || 'bot';
    const key = kind + ':' + (h.bot.id || String(h.bot.name || '').toLowerCase());
    if (!key || seen.has(key)) continue;
    seen.add(key);
    unique.push(h.bot);
  }
  const renderKey = unique.map((b) => `${b.kind || 'bot'}:${b.id || ''}:${b.name}:${b.avatarUrl || ''}:${b.updatedAt || ''}:${b.avatar ? JSON.stringify(b.avatar) : ''}`).join('|');
  if (host.getAttribute('data-render-key') === renderKey && host.childElementCount === unique.length) return;
  host.setAttribute('data-render-key', renderKey);
  host.textContent = '';
  for (const bot of unique) {
    const kind = bot.kind || 'bot';
    const chip = document.createElement('span');
    chip.className = 'composer-bot-chip';
    chip.setAttribute('data-mention-kind', kind);
    chip.setAttribute('data-bot-id', bot.id || '');
    chip.setAttribute('data-bot-name', bot.name);

    const avatar = kind === 'friend'
      ? createFriendMentionAvatarElement(bot.raw || bot, 18)
      : kind === 'group'
        ? createGroupMentionAvatarElement(bot.raw || bot, 18)
        : kind === 'device'
          ? createDeviceMentionIconElement(bot.raw || bot, 18)
          : createBotMentionAvatarElement(bot.raw || bot, 18);
    chip.appendChild(avatar);

    const label = document.createElement('span');
    label.className = 'composer-bot-chip-name';
    label.textContent = '@' + bot.name;
    chip.appendChild(label);

    const rm = document.createElement('button');
    rm.type = 'button';
    rm.className = 'composer-bot-chip-remove';
    rm.setAttribute('aria-label', 'Remove @' + bot.name);
    rm.textContent = '×';
    rm.addEventListener('mousedown', (e) => {
      e.preventDefault();
    });
    rm.addEventListener('click', (e) => {
      e.stopPropagation();
      removeBotMentionFromInput(input, bot);
    });
    chip.appendChild(rm);

    host.appendChild(chip);
  }
}
