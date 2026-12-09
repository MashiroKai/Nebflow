import test from 'node:test';
import assert from 'node:assert/strict';

import {
  resolveTargetDisplayName,
  buildForwardTargets,
  filterForwardTargets,
  buildSourceLocator,
  buildSourcePreviewSummary,
  buildBotForwardPayload,
  buildSocialForwardPayloads,
} from '../src/main/resources/web/js/forwardPickerCore.js';

test('resolveTargetDisplayName follows remark > displayName > username > title > conversationId', () => {
  assert.equal(resolveTargetDisplayName({ remark: '小李备注', displayName: '李雷', username: 'lilei', title: 'T', conversationId: 'c1' }), '小李备注');
  assert.equal(resolveTargetDisplayName({ displayName: '李雷', username: 'lilei', title: 'T', conversationId: 'c1' }), '李雷');
  assert.equal(resolveTargetDisplayName({ username: 'lilei', title: 'T', conversationId: 'c1' }), 'lilei');
  assert.equal(resolveTargetDisplayName({ title: '产品群', conversationId: 'c1' }), '产品群');
  assert.equal(resolveTargetDisplayName({ conversationId: 'c1' }), 'c1');
});

test('buildForwardTargets groups recent / bot / friend / group / device and excludes current', () => {
  const conversations = [
    { conversationId: 'c-f1', friend: { userId: 1, name: 'Alice', remark: '阿丽', neblinkId: 'nl-a' }, lastMessage: { createdAtMs: 5000 } },
    { conversationId: 'c-f2', friend: { userId: 2, name: 'Bob', neblinkId: 'nl-b' }, lastMessage: { createdAtMs: 2000 } },
    { conversationId: 'c-g1', kind: 'group', title: '研发群', memberCount: 5, lastMessage: { createdAtMs: 7000 } },
    { conversationId: 'device:dev-1', kind: 'device', device: { deviceId: 'dev-1', name: 'MacBook', os: 'macos' }, lastMessage: { createdAtMs: 3000 } },
  ];
  const bots = [
    { id: 10, name: 'CodeBot', sessionId: 'bot-sess-10', updatedAt: 6000 },
  ];
  const sessions = [
    { id: 'main-1', name: 'Spider', updatedAt: 4000 },
    { id: 'temp-1', sessionKind: 'temp', name: '临时会话1', updatedAt: 1000 },
    { id: 'pending-temp-9', sessionKind: 'temp', name: 'Pending' },
  ];

  const groups = buildForwardTargets({
    conversations,
    bots,
    sessions,
    currentConvId: 'c-f2',
  });

  assert.deepEqual(groups.map((g) => g.key), ['recent', 'bot', 'friend', 'group', 'device']);
  assert.equal(groups.find((g) => g.key === 'friend').items.length, 1);
  assert.equal(groups.find((g) => g.key === 'friend').items[0].displayName, '阿丽');
  assert.equal(groups.find((g) => g.key === 'bot').items.length, 3);
  assert.equal(groups.find((g) => g.key === 'recent').items[0].displayName, '研发群');
});

test('filterForwardTargets matches displayName, remark, subtitle and drops empty groups', () => {
  const groups = buildForwardTargets({
    conversations: [
      { conversationId: 'c-f1', friend: { userId: 1, name: 'Alice', remark: '财务小王', neblinkId: 'nl-wang' } },
      { conversationId: 'c-g1', kind: 'group', title: '发布讨论组' },
    ],
    bots: [{ id: 1, name: 'DevOpsBot', sessionId: 'bot-sess-1' }],
  });

  const byRemark = filterForwardTargets(groups, '小王');
  assert.equal(byRemark.length, 1);
  assert.equal(byRemark[0].key, 'friend');
  assert.equal(byRemark[0].items[0].displayName, '财务小王');

  const byBot = filterForwardTargets(groups, 'devops');
  assert.equal(byBot.length, 1);
  assert.equal(byBot[0].key, 'bot');

  const none = filterForwardTargets(groups, 'nonexistent-xyz');
  assert.equal(none.length, 0);
});

test('buildSourceLocator constructs canonical nfmsg:// URI for friend/group/device and skips bot', () => {
  const f = buildSourceLocator({ kind: 'friend', conversationId: 'conv-1', messageId: 101, conversationName: 'Alice' });
  assert.equal(f.ok, true);
  assert.equal(f.value.uri, 'nfmsg://friend/conv-1?m=101');

  const g = buildSourceLocator({ kind: 'group', conversationId: 'grp/a', messageId: 'm-9' });
  assert.equal(g.ok, true);
  assert.equal(g.value.uri, 'nfmsg://group/grp%2Fa?m=m-9');

  const d = buildSourceLocator({ kind: 'device', conversationId: 'dev-1', messageId: 'uuid-1' });
  assert.equal(d.ok, true);
  assert.equal(d.value.uri, 'nfmsg://device/dev-1?m=uuid-1');

  const b = buildSourceLocator({ kind: 'bot', sessionId: 'bot-sess-1', messageId: 'c-1' });
  assert.equal(b.ok, false);
});

test('buildBotForwardPayload includes nfmsg:// locator in ref.source without exposing it in display', () => {
  const payload = buildBotForwardPayload({
    source: {
      kind: 'friend',
      conversationId: 'conv-88',
      conversationName: '胜意',
      messageId: 456,
      senderName: '胜意',
      friendNeblinkId: 'nl-shengyi',
      direction: 'in',
      date: '2026-12-09 22:30',
      body: '帮我查一下这个报错',
    },
    target: {
      targetKind: 'bot',
      sessionId: 'bot-sess-7',
      displayName: 'CodeBot',
    },
    note: '',
    defaultPrompt: '请查看转发的消息',
  });

  assert.equal(payload.sessionId, 'bot-sess-7');
  assert.equal(payload.content, '请查看转发的消息');
  assert.equal(payload.locatorUri, 'nfmsg://friend/conv-88?m=456');
  assert.equal(payload.refs.length, 1);
  const ref = payload.refs[0];
  assert.equal(ref.refType, 'friend-message');
  assert.equal(ref.source.locator, 'nfmsg://friend/conv-88?m=456');
  assert.equal(ref.source.sourceKind, 'friend');
  assert.ok(!ref.display.label.includes('nfmsg://'));
  assert.ok(!ref.display.preview.includes('nfmsg://'));
});

test('buildSocialForwardPayloads preserves note, body, and attachmentIds', () => {
  const res = buildSocialForwardPayloads({
    source: {
      kind: 'friend',
      body: '合同已确认',
      attachments: [{ attachmentId: 'att-1', type: 'file', name: 'a.pdf' }],
    },
    target: { targetKind: 'group', conversationId: 'grp-1' },
    note: '请大家查收',
  });
  assert.equal(res.targetKind, 'group');
  assert.deepEqual(res.texts, ['请大家查收', '合同已确认']);
  assert.deepEqual(res.attachmentIds, ['att-1']);

  const summary = buildSourcePreviewSummary({
    body: '',
    attachments: [{ type: 'image', name: 'pic.png' }],
  }, { attachmentImage: '[图片]' });
  assert.equal(summary, '[图片]');
});
