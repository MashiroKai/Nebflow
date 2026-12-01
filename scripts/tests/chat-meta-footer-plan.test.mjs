// chat-meta-footer-plan.test.mjs — 行 footer 归属裁定红测（chatmeta 批 2026-12-01）。
// 作者令：每个可见行恰好一个 footer；叠卡＋文件卡整组共用最下方一枚；
// 无可见内容行零 footer；连续两条消息各归属其行。
// 载体：node 直跑——chatItem.js 的相对导入按 data:URL 桩替换（resolveLineFooterPlan
// 为纯裁定，零 DOM）。
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';

async function loadChatItem() {
  const file = new URL('../../src/main/resources/web/js/chatItem.js', import.meta.url);
  const source = await readFile(file, 'utf8');
  const stubs = [
    "const chatFooter = (c) => ({ childElementCount: 0 });",
    "const chatFooterDivider = (c) => ({});",
    "const chatFooterTime = (c) => ({});",
    "const mainBubbleClass = () => '';",
    "const formatFooterTime = () => '';",
    "const bindTimeToggle = () => {};",
    "const createMsgCopyButton = () => ({});",
  ].join('\n');
  const stripped = source.replace(/^import [^;]+ from '\.\/[^']+';.*$/gm, '');
  return import('data:text/javascript,' + encodeURIComponent(stubs + '\n' + stripped));
}

/** 行 footer 节数统计（装配点语义镜像：plan 决定落几枚节点）。 */
function footersOnLine(plan) {
  return (plan.appendGroupFooter ? 1 : 0) + (plan.appendMeta ? 1 : 0);
}

test('只含卡片的消息 → 恰一个 footer（组 footer 承担，meta 退场）', async () => {
  const { resolveLineFooterPlan } = await loadChatItem();
  const plan = resolveLineFooterPlan({ bubbleVisible: false, hasAttGroup: true, attGroupChildren: 2, hasGroupFooter: true });
  assert.equal(plan.appendGroupFooter, true);
  assert.equal(plan.mergeMetaIntoGroupFooter, true);
  assert.equal(plan.appendMeta, false);
  assert.equal(footersOnLine(plan), 1);
});

test('叠卡＋文件卡同组 → 恰一个 footer', async () => {
  const { resolveLineFooterPlan } = await loadChatItem();
  const plan = resolveLineFooterPlan({ bubbleVisible: false, hasAttGroup: true, attGroupChildren: 6, hasGroupFooter: true });
  assert.equal(footersOnLine(plan), 1);
});

test('带正文的叠卡行同样只挂组 footer（不另出 meta）', async () => {
  const { resolveLineFooterPlan } = await loadChatItem();
  const plan = resolveLineFooterPlan({ bubbleVisible: true, hasAttGroup: true, attGroupChildren: 3, hasGroupFooter: true });
  assert.equal(footersOnLine(plan), 1);
  assert.equal(plan.appendMeta, false);
});

test('连续两条普通消息 → 各自恰一个 meta footer', async () => {
  const { resolveLineFooterPlan } = await loadChatItem();
  const a = resolveLineFooterPlan({ bubbleVisible: true, hasAttGroup: false, attGroupChildren: 0, hasGroupFooter: false });
  const b = resolveLineFooterPlan({ bubbleVisible: true, hasAttGroup: false, attGroupChildren: 0, hasGroupFooter: false });
  assert.equal(footersOnLine(a), 1);
  assert.equal(footersOnLine(b), 1);
  assert.equal(a.appendMeta && b.appendMeta, true);
});

test('无可见内容行（无正文、附件区空、无组 footer）→ 零 footer', async () => {
  const { resolveLineFooterPlan } = await loadChatItem();
  const plan = resolveLineFooterPlan({ bubbleVisible: false, hasAttGroup: true, attGroupChildren: 0, hasGroupFooter: false });
  assert.equal(footersOnLine(plan), 0);
});
