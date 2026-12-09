// 微信式消息列表统一动态排序：置顶优先 + 非置顶（Bot/好友/群/设备统一混排）按最新消息时间戳倒序。

/**
 * Normalize epoch seconds, epoch milliseconds, or ISO date string into epoch ms.
 * @param {number | string | null | undefined} ts
 * @returns {number}
 */
export function toEpochMs(ts) {
  if (ts == null || ts === '') return 0;
  if (typeof ts === 'number') return ts < 1e12 ? ts * 1000 : ts;
  const ms = Date.parse(ts);
  return Number.isNaN(ms) ? 0 : ms;
}

/**
 * Extract sort timestamp (epoch ms) for a social/device conversation row.
 * Falls back from lastMessage.createdAt -> lastMessageAt -> updatedAt -> createdAt -> 0.
 * @param {any} conv
 * @returns {number}
 */
export function convSortTimestamp(conv) {
  if (!conv) return 0;
  return (
    toEpochMs(conv.lastMessage && conv.lastMessage.createdAt) ||
    toEpochMs(conv.lastMessageAt) ||
    toEpochMs(conv.updatedAt) ||
    toEpochMs(conv.createdAt) ||
    0
  );
}

/**
 * Extract sort timestamp (epoch ms) for a bot/temp session row.
 * Matches botSessionRow display priority: lastMessageAt -> updatedAt -> createdAt -> 0.
 * @param {any} session
 * @returns {number}
 */
export function sessionSortTimestamp(session) {
  if (!session) return 0;
  return (
    toEpochMs(session.lastMessageAt) ||
    toEpochMs(session.updatedAt) ||
    toEpochMs(session.createdAt) ||
    0
  );
}

/**
 * Build unified sorted chat list entries:
 * 1. Pinned items always come first (sorted by latest message timestamp descending, then default order).
 * 2. Unpinned items (bot, temp, direct friend, group, device) are mixed together and sorted by latest message timestamp descending.
 * 3. Items without any timestamp fall back to their relative default order (`idx`).
 * @param {any[]} visibleConvs
 * @param {any[]} visibleBotTemp
 * @param {{ isConvPinned: (c: any) => boolean, isSessionPinned: (s: any) => boolean }} opts
 * @returns {Array<{ kind: 'conv' | 'botTemp', pinned: number, ts: number, idx: number, item: any }>}
 */
export function buildSortedChatEntries(visibleConvs, visibleBotTemp, { isConvPinned, isSessionPinned }) {
  const convList = Array.isArray(visibleConvs) ? visibleConvs : [];
  const sessList = Array.isArray(visibleBotTemp) ? visibleBotTemp : [];
  /** @type {Array<{ kind: 'conv' | 'botTemp', pinned: number, ts: number, idx: number, item: any }>} */
  const entries = [];
  for (let i = 0; i < convList.length; i++) {
    const c = convList[i];
    if (!c) continue;
    entries.push({
      kind: 'conv',
      pinned: isConvPinned(c) ? 1 : 0,
      ts: convSortTimestamp(c),
      idx: i,
      item: c,
    });
  }
  const offset = convList.length;
  for (let i = 0; i < sessList.length; i++) {
    const s = sessList[i];
    if (!s) continue;
    entries.push({
      kind: 'botTemp',
      pinned: isSessionPinned(s) ? 1 : 0,
      ts: sessionSortTimestamp(s),
      idx: offset + i,
      item: s,
    });
  }
  entries.sort((a, b) => (b.pinned - a.pinned) || (b.ts - a.ts) || (a.idx - b.idx));
  return entries;
}
