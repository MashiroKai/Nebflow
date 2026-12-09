/**
 * Single-source plain-text sanitizer for conversation/session list previews.
 * Pure, DOM-free so both browser modules and Node unit tests can import it.
 */

const RE_REPORT_CLOSED = /<report\b[^>]*>([\s\S]*?)<\/report>/gi;
const RE_REPORT_TAG = /<\/?report\b[^>]*>/gi;
const RE_DETAILS_CLOSED = /<details\b[^>]*>[\s\S]*?<\/details>/gi;
const RE_DETAILS_UNCLOSED = /<details\b[^>]*>[\s\S]*$/gi;

// [引用 · 短名 · 来自 ... · ...]\n正文\n[引用结束 · ...]
const RE_QUOTE_EXPANDED = /\[引用\s*·\s*([^·\n]+?)\s*·[^\n]*\][\s\S]*?\[引用结束\s*·[^\n]*\]/g;
// Truncated expanded quote block (when pre-sliced before [引用结束])
const RE_QUOTE_EXPANDED_OPEN = /\[引用\s*·\s*([^·\n]+?)\s*·[^\n]*\][\s\S]*$/g;

// [引用未能解析：{{msg:...}}] 原因：...
const RE_UNRESOLVED_QUOTE = /\[(?:引用未能解析|unresolved\s+quote)[：:]\s*([^\]]*)\](?:[ \t]*(?:原因|reason)[：:](?:[^\n]*?请让发送方[^\n]*?(?:重写|修正)[。！？]?|[^\n]*))?/gi;
const RE_UNRESOLVED_QUOTE_OPEN = /\[(?:引用未能解析|unresolved\s+quote)[：:]([^\n]*)$/gi;

const RE_MSG_TOKEN = /\{\{msg[：:]([^{}\n]*)\}\}/gi;
const RE_MSG_TOKEN_OPEN = /\{\{msg[：:]([^\n]*)$/gi;

const RE_DELEGATE_TOKEN = /\{\{delegate[：:]([^{}\n]*)\}\}/gi;
const RE_DELEGATE_TOKEN_OPEN = /\{\{delegate[：:]([^\n]*)$/gi;

const RE_TAKEOVER_TOKEN = /\{\{takeover[：:][^{}\n]*\}\}/gi;
const RE_TAKEOVER_TOKEN_OPEN = /\{\{takeover[：:][^\n]*$/gi;

const RE_FENCE_CLOSED = /```([^\n`]*)\n?([\s\S]*?)```/g;
const RE_FENCE_OPEN = /```([^\n`]*)\n?([\s\S]*)$/g;

const RE_HTML_BLOCK_TAG = /<\/?(?:p|div|br|hr|li|tr|td|th|h[1-6]|blockquote|pre|section|article|header|footer)\b[^>]*>/gi;
const RE_HTML_INLINE_TAG = /<\/?[a-zA-Z][a-zA-Z0-9:-]*(?:\s+[^>]*)?>/g;
const RE_HTML_OPEN_TAIL = /<[a-zA-Z][a-zA-Z0-9:-]*(?:\s+[^>\n]*)?$/;

function extractMsgShortName(inner) {
  const s = String(inner || '').trim();
  if (!s) return '';
  const pipeIdx = s.indexOf('|');
  if (pipeIdx >= 0) {
    const raw = s.slice(pipeIdx + 1).replace(/^\\+/, '').trim();
    if (!raw || raw === '未知' || raw.toLowerCase() === 'unknown') return '';
    return raw;
  }
  const spaceMatch = /^\S+\s+(.+)$/.exec(s);
  if (spaceMatch) {
    const raw = spaceMatch[1].trim();
    if (!raw || raw === '未知' || raw.toLowerCase() === 'unknown') return '';
    return raw;
  }
  return '';
}

function formatMsgReplacement(inner) {
  const shortName = extractMsgShortName(inner);
  return shortName ? `[引用: ${shortName}]` : '[引用消息]';
}

function formatDelegateReplacement(inner) {
  const s = String(inner || '').trim();
  const pipeIdx = s.indexOf('|');
  if (pipeIdx >= 0) {
    const name = s.slice(pipeIdx + 1).replace(/^\\+/, '').trim();
    if (name) return name;
  }
  return '[任务]';
}

function formatFenceReplacement(lang, body) {
  const l = String(lang || '').trim().toLowerCase();
  if (l === 'mermaid' || l === 'svg') return ' [图表] ';
  if (l === 'uicard') return ' [卡片] ';
  const lines = String(body || '').split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    const trimmed = lines[i].trim();
    if (trimmed) return ` ${trimmed} `;
  }
  return ' [代码] ';
}

/**
 * Convert raw message/session text into a clean single-line plain-text preview.
 * @param {string} text
 * @returns {string}
 */
export function toPreviewPlainText(text) {
  let out = String(text || '');
  if (!out) return '';

  // 1. Prefer <report>...</report> body when present
  const reportBodies = [];
  RE_REPORT_CLOSED.lastIndex = 0;
  let rm;
  while ((rm = RE_REPORT_CLOSED.exec(out)) !== null) {
    if (rm[1] && rm[1].trim()) reportBodies.push(rm[1].trim());
  }
  if (reportBodies.length > 0) {
    out = reportBodies.join(' ');
  } else {
    out = out.replace(RE_REPORT_TAG, ' ');
  }

  // 2. Strip <details>...</details> collapsible blocks
  out = out.replace(RE_DETAILS_CLOSED, ' ').replace(RE_DETAILS_UNCLOSED, ' ');

  // 3. Stand card & command tokens
  out = out.replace(RE_QUOTE_EXPANDED, (_m, shortName) => {
    const name = String(shortName || '').trim();
    return name ? ` [引用: ${name}] ` : ' [引用消息] ';
  });
  out = out.replace(RE_QUOTE_EXPANDED_OPEN, (_m, shortName) => {
    const name = String(shortName || '').trim();
    return name ? ` [引用: ${name}] ` : ' [引用消息] ';
  });

  out = out.replace(RE_UNRESOLVED_QUOTE, (_m, inner) => {
    const msgMatch = /\{\{msg[：:]([^{}\n]*)\}\}/i.exec(inner || '');
    if (msgMatch) return ` ${formatMsgReplacement(msgMatch[1])} `;
    return ' [引用消息] ';
  });
  out = out.replace(RE_UNRESOLVED_QUOTE_OPEN, (_m, tail) => {
    const msgMatch = /\{\{msg[：:]([^}\n]*)/i.exec(tail || '');
    if (msgMatch) {
      const shortName = extractMsgShortName(msgMatch[1]);
      if (shortName) return ` [引用: ${shortName}] `;
    }
    return ' [引用消息] ';
  });

  out = out.replace(RE_MSG_TOKEN, (_m, inner) => ` ${formatMsgReplacement(inner)} `);
  out = out.replace(RE_MSG_TOKEN_OPEN, (_m, tail) => {
    const shortName = extractMsgShortName(tail);
    return shortName ? ` [引用: ${shortName}] ` : '';
  });

  out = out.replace(RE_DELEGATE_TOKEN, (_m, inner) => ` ${formatDelegateReplacement(inner)} `);
  out = out.replace(RE_DELEGATE_TOKEN_OPEN, (_m, tail) => {
    const pipeIdx = String(tail || '').indexOf('|');
    if (pipeIdx >= 0) {
      const name = String(tail).slice(pipeIdx + 1).trim();
      if (name) return ` ${name} `;
    }
    return '';
  });

  out = out.replace(RE_TAKEOVER_TOKEN, ' [浏览器接管] ');
  out = out.replace(RE_TAKEOVER_TOKEN_OPEN, ' [浏览器接管] ');

  // 4. Fenced code blocks
  out = out.replace(RE_FENCE_CLOSED, (_m, lang, body) => formatFenceReplacement(lang, body));
  out = out.replace(RE_FENCE_OPEN, (_m, lang, body) => formatFenceReplacement(lang, body));

  // 5. HTML tags (keep inner text, add space around block tags)
  out = out
    .replace(RE_HTML_BLOCK_TAG, ' ')
    .replace(RE_HTML_INLINE_TAG, '')
    .replace(RE_HTML_OPEN_TAIL, '');

  // 6. Markdown syntax
  out = out
    .replace(/`([^`\n]+)`/g, '$1')
    .replace(/!\[([^\]]*)\]\([^)]*\)/g, '[图片]')
    .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
    .replace(/\*\*([^*\n]+)\*\*/g, '$1')
    .replace(/__([^_\n]+)__/g, '$1')
    .replace(/~~([^~\n]+)~~/g, '$1')
    .replace(/(^|[\s(（【「])\*([^*\n]+)\*(?=$|[\s.,!?;:，。！？；：)）】」])/g, '$1$2')
    .replace(/(^|[\s(（【「])_([^_\n]+)_(?=$|[\s.,!?;:，。！？；：)）】」])/g, '$1$2')
    .replace(/^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*$/gm, ' ')
    .replace(/^\s{0,3}#{1,6}\s+/gm, '')
    .replace(/^\s{0,3}>\s?/gm, '')
    .replace(/^\s{0,3}[-*+]\s+/gm, '')
    .replace(/^\s{0,3}\d+\.\s+/gm, '')
    .replace(/\|/g, ' ');

  // 7. Collapse whitespace into a single clean line
  return out.replace(/\s+/g, ' ').trim();
}
