import test from 'node:test';
import assert from 'node:assert/strict';
import {
  toEpochMs,
  convSortTimestamp,
  sessionSortTimestamp,
  buildSortedChatEntries,
} from '../src/main/resources/web/js/messages/chatListSort.js';

test('toEpochMs normalizes epoch seconds, epoch ms, ISO strings, and empty values', () => {
  assert.equal(toEpochMs(null), 0);
  assert.equal(toEpochMs(undefined), 0);
  assert.equal(toEpochMs(''), 0);
  assert.equal(toEpochMs(1765260000), 1765260000000);
  assert.equal(toEpochMs(1765260000123), 1765260000123);
  assert.equal(toEpochMs('2026-12-09T06:00:00Z'), Date.parse('2026-12-09T06:00:00Z'));
});

test('convSortTimestamp extracts lastMessage.createdAt (ISO or epoch) and falls back cleanly', () => {
  const iso = '2026-12-09T06:00:00Z';
  assert.equal(
    convSortTimestamp({ conversationId: 'c1', lastMessage: { id: 1, createdAt: iso } }),
    Date.parse(iso),
  );
  assert.equal(
    convSortTimestamp({ conversationId: 'c2', lastMessage: { id: 2, createdAt: 1765260000 } }),
    1765260000000,
  );
  assert.equal(
    convSortTimestamp({ conversationId: 'c3', createdAt: '2026-12-09T05:00:00Z' }),
    Date.parse('2026-12-09T05:00:00Z'),
  );
  assert.equal(convSortTimestamp({ conversationId: 'c4' }), 0);
});

test('buildSortedChatEntries keeps pinned first and mixes bot/friend/group by latest timestamp', () => {
  const pinnedFriend = {
    conversationId: 'conv-pin-friend',
    kind: 'direct',
    lastMessage: { id: 1, createdAt: '2026-12-09T01:00:00Z' },
  };
  const oldBot = {
    id: 'bot-sess-old',
    sessionKind: 'bot',
    lastMessageAt: Date.parse('2026-12-09T03:00:00Z'),
    updatedAt: Date.parse('2026-12-09T03:00:00Z'),
  };
  const newerFriend = {
    conversationId: 'conv-newer-friend',
    kind: 'direct',
    lastMessage: { id: 2, createdAt: '2026-12-09T04:00:00Z' },
  };
  const newestGroup = {
    conversationId: 'conv-newest-group',
    kind: 'group',
    lastMessage: { id: 3, createdAt: '2026-12-09T05:00:00Z' },
  };
  const noMsgFriend = {
    conversationId: 'conv-empty',
    kind: 'direct',
  };

  const pinnedSet = new Set(['conv-pin-friend']);
  const entries = buildSortedChatEntries(
    [pinnedFriend, newerFriend, newestGroup, noMsgFriend],
    [oldBot],
    {
      isConvPinned: (c) => pinnedSet.has(c.conversationId),
      isSessionPinned: (s) => pinnedSet.has(s.id),
    },
  );

  const ids = entries.map((e) => (e.kind === 'conv' ? e.item.conversationId : e.item.id));
  assert.deepEqual(ids, [
    'conv-pin-friend',
    'conv-newest-group',
    'conv-newer-friend',
    'bot-sess-old',
    'conv-empty',
  ]);
});

test('buildSortedChatEntries promotes bot above friend when bot receives a newer message, keeping pinned at top', () => {
  const pinnedBot = {
    id: 'bot-sess-pin',
    sessionKind: 'bot',
    lastMessageAt: Date.parse('2026-12-09T01:00:00Z'),
  };
  const friendA = {
    conversationId: 'conv-friend-a',
    kind: 'direct',
    lastMessage: { id: 10, createdAt: '2026-12-09T04:00:00Z' },
  };
  const botB = {
    id: 'bot-sess-b',
    sessionKind: 'bot',
    lastMessageAt: Date.parse('2026-12-09T06:00:00Z'),
  };

  const entries = buildSortedChatEntries([friendA], [pinnedBot, botB], {
    isConvPinned: () => false,
    isSessionPinned: (s) => s.id === 'bot-sess-pin',
  });

  const ids = entries.map((e) => (e.kind === 'conv' ? e.item.conversationId : e.item.id));
  assert.deepEqual(ids, ['bot-sess-pin', 'bot-sess-b', 'conv-friend-a']);
});

test('sessionSortTimestamp prioritizes lastMessageAt > updatedAt > createdAt', () => {
  assert.equal(sessionSortTimestamp({ lastMessageAt: 3000, updatedAt: 2000, createdAt: 1000 }), 3000000);
  assert.equal(sessionSortTimestamp({ updatedAt: 2000, createdAt: 1000 }), 2000000);
  assert.equal(sessionSortTimestamp({ createdAt: 1000 }), 1000000);
  assert.equal(sessionSortTimestamp({}), 0);
});
