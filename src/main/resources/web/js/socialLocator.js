/**
 * Canonical single-point message locator (`nfmsg://`) shared across frontend and
 * backend (`nebflow.shared.SocialMessageLocator`).
 *
 * Contract (MUST stay byte-for-byte consistent with `SocialMessageLocator.scala`):
 *   - Valid `kind` values: `'friend'`, `'group'`, `'device'` (exact lowercase).
 *   - Structured fields:
 *     `{ kind, conversationId, messageId, createdAt?, senderId?, displayName?, uri }`
 *     where `displayName` prefers local remark > displayName > username/title.
 *   - Canonical URI form:
 *     `nfmsg://<kind>/<encodeURIComponent(conversationId)>?m=<encodeURIComponent(messageId)>`
 *   - Superset of legacy `(replyToConversationId, replyToMessageId)` pair:
 *     `fromReplyPair` upgrades it into a locator and `toReplyPair` projects it back.
 */

export const LOCATOR_SCHEME = 'nfmsg';
export const LOCATOR_PREFIX = 'nfmsg://';
export const VALID_LOCATOR_KINDS = Object.freeze(['friend', 'group', 'device']);
const VALID_KIND_SET = new Set(VALID_LOCATOR_KINDS);

/**
 * Resolve preferred display name (remark > displayName > username/title > fallback).
 * @param {object} [opts]
 * @param {string|null} [opts.remark]
 * @param {string|null} [opts.displayName]
 * @param {string|null} [opts.username]
 * @param {string|null} [opts.title]
 * @param {string|null} [opts.conversationId]
 * @returns {string|null}
 */
export function preferredDisplayName(opts = {}) {
  if (!opts || typeof opts !== 'object') return null;
  const candidates = [opts.remark, opts.displayName, opts.username, opts.title, opts.conversationId];
  for (const c of candidates) {
    if (typeof c === 'string') {
      const t = c.trim();
      if (t.length > 0) return t;
    }
  }
  return null;
}

/**
 * Format canonical `nfmsg://` URI from validated components.
 * @param {string} kind
 * @param {string} conversationId
 * @param {string|number} messageId
 * @returns {string}
 */
export function formatLocatorUri(kind, conversationId, messageId) {
  return `${LOCATOR_PREFIX}${kind}/${encodeURIComponent(conversationId)}?m=${encodeURIComponent(String(messageId))}`;
}

/**
 * Build and validate a structured `SocialMessageLocator`.
 * @param {object} input
 * @param {string} input.kind
 * @param {string} input.conversationId
 * @param {string|number} input.messageId
 * @param {number|null} [input.createdAt]
 * @param {string|null} [input.senderId]
 * @param {string|null} [input.displayName]
 * @returns {{ ok: true, value: object } | { ok: false, error: string }}
 */
export function buildLocator(input) {
  if (!input || typeof input !== 'object') {
    return { ok: false, error: 'Invalid locator: input must be an object.' };
  }
  const kind = typeof input.kind === 'string' ? input.kind.trim() : '';
  const conversationId = typeof input.conversationId === 'string' ? input.conversationId.trim() : '';
  const rawMsgId = (typeof input.messageId === 'number' && Number.isFinite(input.messageId))
    ? String(input.messageId)
    : (typeof input.messageId === 'string' ? input.messageId.trim() : '');

  if (!VALID_KIND_SET.has(kind)) {
    return { ok: false, error: `Invalid locator kind '${kind}' (expected one of: friend, group, device).` };
  }
  if (!conversationId) {
    return { ok: false, error: 'Invalid locator: conversationId must be non-empty.' };
  }
  if (!rawMsgId) {
    return { ok: false, error: 'Invalid locator: messageId must be non-empty.' };
  }

  const createdAt = (typeof input.createdAt === 'number' && Number.isFinite(input.createdAt) && input.createdAt >= 0)
    ? input.createdAt
    : null;
  const senderId = (typeof input.senderId === 'string' && input.senderId.trim()) ? input.senderId.trim() : null;
  const displayName = (typeof input.displayName === 'string' && input.displayName.trim()) ? input.displayName.trim() : null;

  return {
    ok: true,
    value: {
      kind,
      conversationId,
      messageId: rawMsgId,
      createdAt,
      senderId,
      displayName,
      uri: formatLocatorUri(kind, conversationId, rawMsgId)
    }
  };
}

/**
 * Parse and validate an `nfmsg://` URI string.
 * @param {string} rawUri
 * @returns {{ ok: true, value: object } | { ok: false, error: string }}
 */
export function parseLocator(rawUri) {
  const s = typeof rawUri === 'string' ? rawUri.trim() : '';
  if (!s) {
    return { ok: false, error: 'Invalid locator URI: empty string.' };
  }
  if (!s.startsWith(LOCATOR_PREFIX)) {
    return { ok: false, error: `Invalid locator URI: must start with '${LOCATOR_PREFIX}'.` };
  }
  if (s.includes('#')) {
    return { ok: false, error: "Invalid locator URI: fragment '#' is not allowed." };
  }
  const rest = s.slice(LOCATOR_PREFIX.length);
  const qIdx = rest.indexOf('?');
  if (qIdx < 0) {
    return { ok: false, error: "Invalid locator URI: missing '?m=<messageId>' query." };
  }
  const authAndPath = rest.slice(0, qIdx);
  const query = rest.slice(qIdx + 1);
  if (query.includes('?')) {
    return { ok: false, error: "Invalid locator URI: unexpected '?' in query." };
  }
  const slashIdx = authAndPath.indexOf('/');
  if (slashIdx <= 0) {
    return { ok: false, error: "Invalid locator URI: missing '<kind>/<conversationId>'." };
  }
  const kind = authAndPath.slice(0, slashIdx);
  const rawConv = authAndPath.slice(slashIdx + 1);
  if (!VALID_KIND_SET.has(kind)) {
    return { ok: false, error: `Invalid locator kind '${kind}' (expected one of: friend, group, device).` };
  }
  if (!rawConv || rawConv.includes('/')) {
    return { ok: false, error: 'Invalid locator URI: conversationId must be a single non-empty path segment.' };
  }
  let convId;
  try {
    convId = decodeURIComponent(rawConv);
  } catch {
    return { ok: false, error: `Invalid percent-encoding in '${rawConv}'` };
  }

  const pairs = query.split('&');
  if (pairs.some((p) => p.length === 0)) {
    return { ok: false, error: 'Invalid locator URI: malformed query parameter.' };
  }
  if (pairs.length !== 1) {
    return { ok: false, error: "Invalid locator URI: expected exactly one 'm' query parameter." };
  }
  const pair = pairs[0];
  const eqIdx = pair.indexOf('=');
  if (eqIdx <= 0) {
    return { ok: false, error: `Invalid locator URI: malformed query '${pair}'.` };
  }
  const k = pair.slice(0, eqIdx);
  const v = pair.slice(eqIdx + 1);
  if (k !== 'm') {
    return { ok: false, error: `Invalid locator URI: unsupported query parameter '${k}'.` };
  }
  if (!v) {
    return { ok: false, error: "Invalid locator URI: empty 'm' parameter." };
  }
  let msgId;
  try {
    msgId = decodeURIComponent(v);
  } catch {
    return { ok: false, error: `Invalid percent-encoding in '${v}'` };
  }
  return buildLocator({ kind, conversationId: convId, messageId: msgId });
}

/**
 * Convenience helper returning the parsed locator object or `null`.
 * @param {string} rawUri
 * @returns {object|null}
 */
export function tryParseLocator(rawUri) {
  const res = parseLocator(rawUri);
  return res.ok ? res.value : null;
}

/**
 * Upgrade legacy `(replyToConversationId, replyToMessageId)` pair into a locator.
 * @param {object} opts
 * @param {string} opts.kind
 * @param {string} opts.replyToConversationId
 * @param {number|string} opts.replyToMessageId
 * @param {number|null} [opts.createdAt]
 * @param {string|null} [opts.senderId]
 * @param {string|null} [opts.displayName]
 * @returns {{ ok: true, value: object } | { ok: false, error: string }}
 */
export function fromReplyPair(opts) {
  if (!opts || typeof opts !== 'object') {
    return { ok: false, error: 'Invalid reply pair: input must be an object.' };
  }
  const convId = typeof opts.replyToConversationId === 'string' ? opts.replyToConversationId.trim() : '';
  const rawId = Number(opts.replyToMessageId);
  if (!convId) {
    return { ok: false, error: 'Invalid reply pair: replyToConversationId is missing.' };
  }
  if (!Number.isInteger(rawId) || rawId <= 0) {
    return { ok: false, error: 'Invalid reply pair: replyToMessageId must be > 0.' };
  }
  return buildLocator({
    kind: opts.kind,
    conversationId: convId,
    messageId: String(rawId),
    createdAt: opts.createdAt ?? null,
    senderId: opts.senderId ?? null,
    displayName: opts.displayName ?? null
  });
}

/**
 * Project a locator back to legacy `{ replyToConversationId, replyToMessageId }`.
 * @param {object} locator
 * @returns {{ replyToConversationId: string, replyToMessageId: number|null } | null}
 */
export function toReplyPair(locator) {
  if (!locator || typeof locator !== 'object' || !locator.conversationId) return null;
  const num = Number(locator.messageId);
  const replyToMessageId = (Number.isInteger(num) && num > 0) ? num : null;
  return {
    replyToConversationId: locator.conversationId,
    replyToMessageId
  };
}
