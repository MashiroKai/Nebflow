import test from 'node:test';
import assert from 'node:assert/strict';

import {
  resolveTargetDisplayName,
  buildForwardTargets,
  filterForwardTargets,
  buildSourceLocator,
  buildSourcePreviewSummary,
  buildForwardPreviewSummary,
  buildBotForwardPayload,
  buildSocialForwardPlan,
  normalizeForwardSources,
  sourceForwardability,
  planForward,
  FORWARD_MODE_EACH,
  FORWARD_MODE_MERGE,
  FORWARD_MODES,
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
    sources: [{
      kind: 'friend',
      conversationId: 'conv-88',
      conversationName: '胜意',
      messageId: 456,
      senderName: '胜意',
      friendNeblinkId: 'nl-shengyi',
      direction: 'in',
      date: '2026-12-09 22:30',
      body: '帮我查一下这个报错',
    }],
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
  assert.deepEqual(payload.locatorUris, ['nfmsg://friend/conv-88?m=456']);
  assert.equal(payload.refs.length, 1);
  const ref = payload.refs[0];
  assert.equal(ref.refType, 'friend-message');
  assert.equal(ref.source.locator, 'nfmsg://friend/conv-88?m=456');
  assert.equal(ref.source.sourceKind, 'friend');
  assert.ok(!ref.display.label.includes('nfmsg://'));
  assert.ok(!ref.display.preview.includes('nfmsg://'));
});

test('buildBotForwardPayload packs a message SET into one frame with N refs in order', () => {
  const payload = buildBotForwardPayload({
    sources: [
      { kind: 'friend', conversationId: 'c1', messageId: 1, body: '第一条', date: 'd1' },
      { kind: 'friend', conversationId: 'c1', messageId: 2, body: '第二条', date: 'd2' },
      { kind: 'friend', conversationId: 'c1', messageId: 3, body: '第三条', date: 'd3' },
    ],
    target: { targetKind: 'bot', sessionId: 'bot-sess-9' },
    note: '看这三条',
  });
  assert.equal(payload.content, '看这三条');
  assert.equal(payload.refs.length, 3);
  assert.deepEqual(
    payload.refs.map((r) => r.source.messageId),
    ['1', '2', '3'],
  );
  assert.deepEqual(payload.locatorUris, [
    'nfmsg://friend/c1?m=1', 'nfmsg://friend/c1?m=2', 'nfmsg://friend/c1?m=3',
  ]);
});

test('buildSocialForwardPlan puts the note first, then one message per source in order', () => {
  const res = buildSocialForwardPlan({
    sources: [
      { kind: 'friend', conversationId: 'c1', messageId: 1, body: '合同已确认', attachments: [{ attachmentId: 'att-1', type: 'file', name: 'a.pdf' }] },
      { kind: 'friend', conversationId: 'c1', messageId: 2, body: '第二条' },
    ],
    target: { targetKind: 'group', conversationId: 'grp-1' },
    note: '请大家查收',
  });
  assert.equal(res.targetKind, 'group');
  assert.equal(res.messages.length, 3);
  assert.deepEqual(res.messages[0], { text: '请大家查收', summary: '请大家查收', attachmentIds: [], isNote: true });
  assert.deepEqual(res.messages[1], { text: '合同已确认', summary: '合同已确认', attachmentIds: ['att-1'], isNote: false });
  assert.deepEqual(res.messages[2].text, '第二条');
  assert.deepEqual(res.skipped, []);

  const summary = buildSourcePreviewSummary({
    body: '',
    attachments: [{ type: 'image', name: 'pic.png' }],
  }, { attachmentImage: '[图片]' });
  assert.equal(summary, '[图片]');
});

test('sourceForwardability opens device sources and attachments (author ruling 1) and still drops unsent rows', () => {
  // 设备来源：裁定 1「全目标」⇒ 不再跳过。
  assert.deepEqual(sourceForwardability({ kind: 'device', conversationId: 'dev-1', messageId: 'u-1', body: 'hi' }), { ok: true, why: '' });
  // 附件消息：不再跳过（有正文 ⇒ 正文 + 附件 id 一起转）。
  assert.deepEqual(sourceForwardability({ kind: 'friend', conversationId: 'c1', messageId: 5, body: 'x', attachments: [{ attachmentId: 'a' }] }), { ok: true, why: '' });
  // 纯附件：可转（attachmentIds 承载内容；无 id 时降级为文字摘要）。
  assert.equal(sourceForwardability({ kind: 'friend', conversationId: 'c1', messageId: 6, body: '', attachments: [{ type: 'image', name: 'p.png' }] }).ok, true);
  // 未落行的乐观项：仍然跳过。
  assert.deepEqual(sourceForwardability({ kind: 'friend', conversationId: 'c1', messageId: 'fm-tmp-1', body: 'x' }), { ok: false, why: 'unsent' });
  // 无正文无附件：跳过。
  assert.deepEqual(sourceForwardability({ kind: 'friend', conversationId: 'c1', messageId: 7, body: '' }), { ok: false, why: 'empty' });
});

test('normalizeForwardSources preserves the given order and rejects unusable items', () => {
  const { sources, rejected } = normalizeForwardSources([
    { kind: 'friend', conversationId: 'c1', messageId: 3, body: 'b' },
    null,
    { kind: 'group', conversationId: 'g1', messageId: 'x', body: 'a' },
    { body: 'no id at all' },
  ]);
  assert.deepEqual(sources.map((s) => s.messageId), ['3', 'x']);
  assert.equal(rejected.length, 2);
  // 单条与集合是同一条载荷面。
  const single = normalizeForwardSources({ kind: 'friend', conversationId: 'c1', messageId: 9, body: 'z' });
  assert.equal(single.sources.length, 1);
});

test('planForward is the single mode switch: each works end to end, merge reports itself unavailable', () => {
  const sources = [
    { kind: 'friend', conversationId: 'c1', messageId: 1, body: '一' },
    { kind: 'friend', conversationId: 'c1', messageId: 2, body: '二' },
  ];
  // each 模式（本批唯一可执行）+ 好友目标 ⇒ REST 腿，两条独立消息。
  const each = planForward({ sources, target: { targetKind: 'friend', friendUserId: 'u-1', conversationId: 'c2' }, note: 'n', mode: FORWARD_MODE_EACH });
  assert.equal(each.ok, true);
  assert.equal(each.transport, 'social-rest');
  assert.deepEqual(each.payload.messages.map((m) => m.text), ['n', '一', '二']);

  // 设备目标 ⇒ dropbox 腿（同一条载荷）。
  const dev = planForward({ sources, target: { targetKind: 'device', conversationId: 'device:dev-1', deviceId: 'dev-1' } });
  assert.equal(dev.ok, true);
  assert.equal(dev.transport, 'device-dropbox');

  // Bot 目标 ⇒ 一帧 N refs（不合并、保持 refs 机制）。
  const bot = planForward({ sources, target: { targetKind: 'bot', sessionId: 'bot-sess-1' } });
  assert.equal(bot.ok, true);
  assert.equal(bot.transport, 'bot-ws');
  assert.equal(bot.payload.refs.length, 2);

  // merge 模式 = 批 2 的切换位：在册、可寻址、**明说不可用**（禁静默降级）。
  assert.deepEqual(planForward({ sources, target: { targetKind: 'friend', friendUserId: 'u-1' }, mode: FORWARD_MODE_MERGE }), {
    ok: false, mode: 'merge', reason: 'merge-not-implemented',
  });
  assert.deepEqual(FORWARD_MODES, ['each', 'merge']);
  assert.deepEqual(planForward({ sources, target: {}, mode: 'nope' }), { ok: false, mode: 'nope', reason: 'unknown-mode' });
  assert.deepEqual(planForward({ sources: [], target: { targetKind: 'friend', friendUserId: 'u-1', conversationId: 'c2' } }), { ok: false, mode: 'each', reason: 'empty-payload' });
});

test('buildForwardPreviewSummary caps the preview lines', () => {
  const text = buildForwardPreviewSummary([
    { body: 'a' }, { body: 'b' }, { body: 'c' }, { body: 'd' },
  ], {}, 3);
  assert.equal(text, 'a\nb\nc');
});
