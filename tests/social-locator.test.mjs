import test from 'node:test';
import assert from 'node:assert/strict';

import {
  LOCATOR_PREFIX,
  VALID_LOCATOR_KINDS,
  buildLocator,
  formatLocatorUri,
  fromReplyPair,
  parseLocator,
  preferredDisplayName,
  toReplyPair,
  tryParseLocator
} from '../src/main/resources/web/js/socialLocator.js';

test('VALID_LOCATOR_KINDS and LOCATOR_PREFIX match backend contract', () => {
  assert.deepEqual(VALID_LOCATOR_KINDS, ['friend', 'group', 'device']);
  assert.equal(LOCATOR_PREFIX, 'nfmsg://');
});

test('buildLocator and parseLocator round-trip across friend, group, and device', () => {
  const cases = [
    ['friend', 'conv-123', '42'],
    ['group', 'grp-abc-99', '10086'],
    ['device', 'dev-win-01', 'msg-uuid-1234'],
    ['friend', 'conv with space/slash?x', 'm#1&2=3%4']
  ];
  for (const [kind, conversationId, messageId] of cases) {
    const built = buildLocator({
      kind,
      conversationId,
      messageId,
      createdAt: 1733750000000,
      senderId: 'alice',
      displayName: 'Alice Remark'
    });
    assert.equal(built.ok, true);
    assert.equal(built.value.uri, formatLocatorUri(kind, conversationId, messageId));
    const parsed = parseLocator(built.value.uri);
    assert.equal(parsed.ok, true);
    assert.equal(parsed.value.kind, kind);
    assert.equal(parsed.value.conversationId, conversationId);
    assert.equal(parsed.value.messageId, messageId);
    assert.equal(parsed.value.uri, built.value.uri);
  }
});

test('parseLocator and buildLocator reject invalid inputs', () => {
  const invalidUris = [
    '',
    '   ',
    'http://friend/conv-1?m=1',
    'nfmsg://bot/conv-1?m=1',
    'nfmsg://Friend/conv-1?m=1',
    'nfmsg://friend/conv-1',
    'nfmsg://friend/conv-1?',
    'nfmsg://friend/conv-1?m=',
    'nfmsg://friend/conv-1?x=1',
    'nfmsg://friend/conv-1?m=1&m=2',
    'nfmsg://friend/?m=1',
    'nfmsg://friend/conv-1/extra?m=1',
    'nfmsg://friend/conv-1?m=1#frag',
    'nfmsg://friend/conv%ZZ?m=1',
    'nfmsg://friend/conv-1?m=1%2'
  ];
  for (const raw of invalidUris) {
    assert.equal(parseLocator(raw).ok, false, `Expected failure for '${raw}'`);
    assert.equal(tryParseLocator(raw), null);
  }
  assert.equal(buildLocator({ kind: 'bot', conversationId: 'c1', messageId: '1' }).ok, false);
  assert.equal(buildLocator({ kind: 'friend', conversationId: '  ', messageId: '1' }).ok, false);
  assert.equal(buildLocator({ kind: 'friend', conversationId: 'c1', messageId: '' }).ok, false);
});

test('fromReplyPair and toReplyPair superset conversion', () => {
  const res = fromReplyPair({
    kind: 'friend',
    replyToConversationId: 'conv-9',
    replyToMessageId: 77,
    displayName: 'Bob'
  });
  assert.equal(res.ok, true);
  assert.equal(res.value.uri, 'nfmsg://friend/conv-9?m=77');
  assert.deepEqual(toReplyPair(res.value), {
    replyToConversationId: 'conv-9',
    replyToMessageId: 77
  });
  assert.equal(fromReplyPair({ kind: 'friend', replyToConversationId: '', replyToMessageId: 1 }).ok, false);
  assert.equal(fromReplyPair({ kind: 'friend', replyToConversationId: 'c', replyToMessageId: 0 }).ok, false);
});

test('preferredDisplayName prioritizes remark > displayName > username > title > conversationId', () => {
  assert.equal(
    preferredDisplayName({ remark: 'MyRemark', displayName: 'Alice', username: 'alice01', conversationId: 'c1' }),
    'MyRemark'
  );
  assert.equal(
    preferredDisplayName({ remark: '  ', displayName: 'Alice', username: 'alice01', conversationId: 'c1' }),
    'Alice'
  );
  assert.equal(
    preferredDisplayName({ title: 'DevGroup', conversationId: 'grp-1' }),
    'DevGroup'
  );
});
