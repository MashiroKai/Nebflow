/**
 * Pure data & payload core for the WeChat-style "Select Chat" forward picker (C-2).
 *
 * Zero DOM dependencies so it can be shared between `forwardPicker.js` (browser UI)
 * and Node unit tests (`tests/forward-picker.test.mjs`).
 *
 * Single-point `nfmsg://` locator construction delegates to `./socialLocator.js`.
 */

import {
  buildLocator,
  preferredDisplayName,
  VALID_LOCATOR_KINDS,
} from './socialLocator.js';

const VALID_SOCIAL_KIND_SET = new Set(VALID_LOCATOR_KINDS);

/**
 * Resolve target display name following `remark > displayName > username/title`.
 * @param {object} item
 * @returns {string}
 */
export function resolveTargetDisplayName(item) {
  if (!item || typeof item !== 'object') return '';
  return preferredDisplayName({
    remark: item.remark,
    displayName: item.displayName,
    username: item.username,
    title: item.title,
    conversationId: item.name || item.conversationId || item.sessionId || '',
  }) || '';
}

function normalizeText(v) {
  return typeof v === 'string' ? v.trim() : '';
}

function timestampOf(item) {
  if (!item || typeof item !== 'object') return 0;
  const lm = item.lastMessage;
  if (lm && typeof lm === 'object') {
    const t = Number(lm.createdAtMs ?? lm.createdAt ?? lm.timestamp ?? 0);
    if (Number.isFinite(t) && t > 0) return t;
  }
  const direct = Number(item.updatedAt ?? item.lastActiveAt ?? item.createdAt ?? 0);
  return (Number.isFinite(direct) && direct > 0) ? direct : 0;
}

/**
 * Build grouped target list: recent / bot / friend / group / device.
 * @param {object} opts
 * @param {Array} [opts.conversations] - friend, group, device conversations
 * @param {Array} [opts.bots] - self-built bots from `botMode.getCachedBots()`
 * @param {Array} [opts.sessions] - sessions from `state.sessions` (Spider main + temp)
 * @param {string|null} [opts.currentConvId] - exclude current social conversation
 * @param {string|null} [opts.currentSessionId] - exclude current bot/chat session
 * @param {number} [opts.recentLimit=8]
 * @returns {Array<{ key: string, items: Array<object> }>}
 */
export function buildForwardTargets({
  conversations = [],
  bots = [],
  sessions = [],
  currentConvId = null,
  currentSessionId = null,
  recentLimit = 8,
} = {}) {
  const botItems = [];
  const seenSessionIds = new Set();

  // 1. Spider (main session) & Temp sessions from `sessions`
  for (const s of (Array.isArray(sessions) ? sessions : [])) {
    if (!s || !s.id) continue;
    const sid = String(s.id);
    if (sid.startsWith('pending-temp-')) continue;
    if (currentSessionId && sid === String(currentSessionId)) continue;
    if (s.sessionKind === 'bot') continue; // handled via `bots` (or fallback below)
    if (seenSessionIds.has(sid)) continue;
    seenSessionIds.add(sid);

    const isTemp = s.sessionKind === 'temp';
    const rawName = normalizeText(s.name);
    const displayName = isTemp
      ? (rawName || 'Temp Chat')
      : (rawName || 'Spider');
    botItems.push({
      id: `bot:${sid}`,
      targetKind: 'bot',
      botSubKind: isTemp ? 'temp' : 'spider',
      groupKey: 'bot',
      sessionId: sid,
      displayName,
      subtitle: isTemp ? 'temp' : 'spider',
      searchText: `${displayName} ${sid} ${isTemp ? 'temp' : 'spider'}`.toLowerCase(),
      updatedAt: timestampOf(s),
      session: s,
    });
  }

  // 2. Self-built Bots from `bots`
  for (const b of (Array.isArray(bots) ? bots : [])) {
    if (!b || (!b.id && !b.sessionId)) continue;
    const sid = String(b.sessionId || `bot-sess-${b.id}`);
    if (currentSessionId && sid === String(currentSessionId)) continue;
    if (seenSessionIds.has(sid)) continue;
    seenSessionIds.add(sid);

    const displayName = preferredDisplayName({
      remark: b.remark,
      displayName: b.displayName || b.name,
      username: b.username,
      title: b.title,
      conversationId: sid,
    }) || 'Bot';
    botItems.push({
      id: `bot:${sid}`,
      targetKind: 'bot',
      botSubKind: 'bot',
      groupKey: 'bot',
      sessionId: sid,
      botId: b.id ?? null,
      displayName,
      subtitle: normalizeText(b.description || b.role || 'Bot'),
      searchText: `${displayName} ${b.description || ''} ${sid}`.toLowerCase(),
      updatedAt: timestampOf(b),
      bot: b,
    });
  }

  // 3. Social conversations (friend / group / device)
  const friendItems = [];
  const groupItems = [];
  const deviceItems = [];
  const seenConvIds = new Set();

  for (const c of (Array.isArray(conversations) ? conversations : [])) {
    if (!c || !c.conversationId) continue;
    const cid = String(c.conversationId);
    if (currentConvId && cid === String(currentConvId)) continue;
    if (seenConvIds.has(cid)) continue;
    seenConvIds.add(cid);

    const kind = c.kind === 'group' ? 'group' : (c.kind === 'device' ? 'device' : 'friend');
    if (kind === 'group') {
      const displayName = preferredDisplayName({
        remark: c.remark,
        displayName: c.displayName,
        title: c.title || c.name,
        conversationId: cid,
      }) || cid;
      groupItems.push({
        id: `group:${cid}`,
        targetKind: 'group',
        groupKey: 'group',
        conversationId: cid,
        displayName,
        subtitle: c.memberCount ? `${c.memberCount}` : '',
        searchText: `${displayName} ${cid}`.toLowerCase(),
        updatedAt: timestampOf(c),
        conv: c,
      });
    } else if (kind === 'device') {
      const dev = c.device || {};
      const displayName = preferredDisplayName({
        remark: dev.remark || c.remark,
        displayName: dev.displayName || dev.name || c.displayName,
        username: dev.hostname,
        title: c.title,
        conversationId: dev.deviceId || cid,
      }) || cid;
      const deviceId = String(dev.deviceId || cid.replace(/^device:/, ''));
      deviceItems.push({
        id: `device:${cid}`,
        targetKind: 'device',
        groupKey: 'device',
        conversationId: cid,
        deviceId,
        displayName,
        subtitle: normalizeText(dev.os || dev.platform || ''),
        searchText: `${displayName} ${deviceId} ${dev.os || ''}`.toLowerCase(),
        updatedAt: timestampOf(c),
        conv: c,
      });
    } else {
      const f = c.friend || {};
      const displayName = preferredDisplayName({
        remark: f.remark || c.remark,
        displayName: f.displayName || f.name || c.displayName,
        username: f.username || f.neblinkId,
        title: c.title,
        conversationId: cid,
      }) || cid;
      friendItems.push({
        id: `friend:${cid}`,
        targetKind: 'friend',
        groupKey: 'friend',
        conversationId: cid,
        friendUserId: f.userId ?? null,
        displayName,
        subtitle: normalizeText(f.neblinkId || f.username || ''),
        searchText: `${displayName} ${f.name || ''} ${f.remark || ''} ${f.neblinkId || ''} ${f.username || ''}`.toLowerCase(),
        updatedAt: timestampOf(c),
        conv: c,
      });
    }
  }

  // 4. Recent chats: merge all candidates with activity (or top items) sorted by updatedAt desc
  const allCandidates = [...friendItems, ...groupItems, ...deviceItems, ...botItems];
  const recentItems = allCandidates
    .filter((it) => it.updatedAt > 0)
    .sort((a, b) => b.updatedAt - a.updatedAt)
    .slice(0, recentLimit)
    .map((it) => ({ ...it, groupKey: 'recent' }));

  const groups = [];
  if (recentItems.length > 0) groups.push({ key: 'recent', items: recentItems });
  if (botItems.length > 0) groups.push({ key: 'bot', items: botItems });
  if (friendItems.length > 0) groups.push({ key: 'friend', items: friendItems });
  if (groupItems.length > 0) groups.push({ key: 'group', items: groupItems });
  if (deviceItems.length > 0) groups.push({ key: 'device', items: deviceItems });
  return groups;
}

/**
 * Filter grouped targets by keyword query (case-insensitive).
 * @param {Array<{ key: string, items: Array<object> }>} groups
 * @param {string} query
 * @returns {Array<{ key: string, items: Array<object> }>}
 */
export function filterForwardTargets(groups, query) {
  const q = normalizeText(query).toLowerCase();
  if (!q) return Array.isArray(groups) ? groups : [];
  const out = [];
  for (const g of (Array.isArray(groups) ? groups : [])) {
    const matched = (g.items || []).filter((item) => {
      const hay = `${item.displayName || ''} ${item.subtitle || ''} ${item.searchText || ''}`.toLowerCase();
      return hay.includes(q);
    });
    if (matched.length > 0) {
      out.push({ key: g.key, items: matched });
    }
  }
  return out;
}

/**
 * Construct canonical `nfmsg://` locator for social source messages (friend/group/device).
 * @param {object} source
 * @returns {{ ok: boolean, value: object|null, error?: string }}
 */
export function buildSourceLocator(source) {
  if (!source || typeof source !== 'object') {
    return { ok: false, value: null, error: 'Missing source.' };
  }
  const kind = normalizeText(source.kind);
  if (!VALID_SOCIAL_KIND_SET.has(kind)) {
    return { ok: false, value: null, error: `Not a social locator kind: '${kind}'.` };
  }
  const convId = normalizeText(source.conversationId);
  const rawMsgId = source.messageId != null ? String(source.messageId).trim() : '';
  if (!convId || !rawMsgId) {
    return { ok: false, value: null, error: 'Missing conversationId or messageId.' };
  }
  const displayName = preferredDisplayName({
    remark: source.remark,
    displayName: source.conversationName || source.senderName,
    conversationId: convId,
  });
  return buildLocator({
    kind,
    conversationId: convId,
    messageId: rawMsgId,
    createdAt: typeof source.createdAtMs === 'number' ? source.createdAtMs : null,
    senderId: source.senderId ?? null,
    displayName,
  });
}

/**
 * Summarize source message for preview card (never exposes raw `nfmsg://` URI).
 * @param {object} source
 * @param {object} [labels]
 * @returns {string}
 */
export function buildSourcePreviewSummary(source, labels = {}) {
  if (!source || typeof source !== 'object') return '';
  const body = normalizeText(source.body || source.preview || '');
  const atts = Array.isArray(source.attachments) ? source.attachments : [];
  if (body) return body;
  if (atts.length > 0) {
    const first = atts[0] || {};
    const isImg = first.type === 'image' || (typeof first.mimeType === 'string' && first.mimeType.startsWith('image/'));
    if (isImg) return labels.attachmentImage || '[Image]';
    const name = normalizeText(first.name || first.filename || 'file');
    return (labels.attachmentFile || '[File] {name}').replace('{name}', name);
  }
  return '';
}

/**
 * Build the payload for forwarding a message to a Bot session.
 * Carries canonical `nfmsg://` locator when source is friend/group/device.
 * @param {object} opts
 * @param {object} opts.source
 * @param {object} opts.target
 * @param {string} [opts.note]
 * @param {string} [opts.defaultPrompt]
 * @param {Function} [opts.makeReferenceFn]
 * @returns {{ sessionId: string, content: string, refs: Array<object>, locatorUri: string|null }}
 */
export function buildBotForwardPayload({
  source,
  target,
  note = '',
  defaultPrompt = 'Please check this forwarded message',
  makeReferenceFn = null,
} = {}) {
  if (!target || !target.sessionId) {
    throw new Error('Target bot sessionId is required.');
  }
  const locRes = buildSourceLocator(source);
  const locatorUri = locRes.ok && locRes.value ? locRes.value.uri : null;
  const fullText = String((source && (source.body || source.preview)) || '').slice(0, 4000);
  const preview = fullText.slice(0, 160);
  const convName = preferredDisplayName({
    remark: source && source.remark,
    displayName: source && (source.conversationName || source.senderName),
    conversationId: source && source.conversationId,
  }) || '';

  let ref;
  if (source && VALID_SOCIAL_KIND_SET.has(source.kind)) {
    const refInput = {
      refType: 'friend-message',
      source: {
        kind: 'friend-message',
        sourceKind: source.kind,
        conversationId: source.conversationId || '',
        conversationName: convName,
        messageId: String(source.messageId || ''),
        friendName: source.senderName || convName,
        friendNeblinkId: source.friendNeblinkId || '',
        direction: source.direction === 'out' ? 'out' : 'in',
        date: source.date || '',
        ...(locatorUri ? { locator: locatorUri } : {}),
      },
      content: { fullText, preview },
    };
    ref = typeof makeReferenceFn === 'function'
      ? makeReferenceFn(refInput)
      : {
          type: 'ref',
          refType: 'friend-message',
          id: refInput.source.messageId ? `ref:fm:${refInput.source.messageId}` : 'ref:fm:0',
          source: refInput.source,
          anchor: { kind: 'none' },
          content: { preview, fullText },
          meta: { icon: 'message-circle', typeLabel: source.kind, date: refInput.source.date },
          display: { label: convName || refInput.source.friendName, preview, pageBadge: refInput.source.date },
        };
  } else {
    const refInput = {
      refType: 'chat-message',
      source: {
        messageId: String((source && source.messageId) || ''),
        senderRole: (source && source.direction === 'out') ? 'user' : 'assistant',
        senderName: (source && (source.senderName || source.conversationName)) || 'Bot',
      },
      content: { fullText, excerpt: fullText.slice(0, 80) },
      meta: { ts: (source && source.createdAtMs) || Date.now() },
    };
    ref = typeof makeReferenceFn === 'function'
      ? makeReferenceFn(refInput)
      : {
          type: 'ref',
          refType: 'chat-message',
          id: refInput.source.messageId ? `ref:cm:${refInput.source.messageId}` : 'ref:cm:0',
          source: refInput.source,
          anchor: { kind: 'none' },
          content: refInput.content,
          meta: refInput.meta,
          display: { label: refInput.source.senderName, preview: refInput.content.excerpt, pageBadge: '' },
        };
  }

  const trimmedNote = normalizeText(note);
  const content = trimmedNote || normalizeText(defaultPrompt) || 'Please check this forwarded message';

  return {
    sessionId: String(target.sessionId),
    content,
    refs: [ref],
    locatorUri,
  };
}

/**
 * Build outbound message list for forwarding to friend / group / device.
 * @param {object} opts
 * @param {object} opts.source
 * @param {object} opts.target
 * @param {string} [opts.note]
 * @returns {{ targetKind: string, texts: Array<string>, attachmentIds: Array<string>, attachments: Array<object> }}
 */
export function buildSocialForwardPayloads({ source, target, note = '' } = {}) {
  const texts = [];
  const trimmedNote = normalizeText(note);
  if (trimmedNote) texts.push(trimmedNote);

  const body = source && typeof source.body === 'string' ? source.body.trim() : '';
  const atts = Array.isArray(source && source.attachments) ? source.attachments : [];
  const attachmentIds = atts
    .map((a) => (a && (a.attachmentId || a.id) ? String(a.attachmentId || a.id) : ''))
    .filter(Boolean);

  if (body) {
    texts.push(body);
  } else if (atts.length > 0 && attachmentIds.length === 0) {
    // Fallback summary when forwarding an attachment without downloadable ID (e.g. bot/device ref)
    texts.push(buildSourcePreviewSummary(source));
  }

  return {
    targetKind: (target && target.targetKind) || 'friend',
    texts,
    attachmentIds,
    attachments: atts,
  };
}
