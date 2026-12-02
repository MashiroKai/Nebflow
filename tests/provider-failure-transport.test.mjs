// provider-failure-transport.test.mjs — 可证传输中断呈现链（provider-unknown-live-regression 批，静态档）。
//
// 作者令（2026-11-29）：「内部工具循环与传输中断按可证类别区分」。后端
// ProviderFailureGroups.presentation 新增 `transport`（流无输出看门狗 / chunked 流读错误
// 等传输层证据、无 provider 归因），前端两处 presentation→i18n 键链必须同枚举收编：
//   ① providerFailureStatus.js 卡面 titleKey 认 transport（新键在两语言文件齐备）；
//   ② bgAgents.js 摘要行键链认 transport；
//   ③ transport 组保留「等待恢复」预期行（与 availability/unattributed 同面）。
// 任一环断开 ⇒ 红（node --test 静态档，无浏览器）。

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const WEB = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'main', 'resources', 'web', 'js');
const read = (f) => readFileSync(join(WEB, f), 'utf8');

test('① 卡面 titleKey 认 transport，键在两语言文件齐备', () => {
  const card = read('providerFailureStatus.js');
  // 条件与 ? 之间允许多行行内注释（措辞纪律注）。
  assert.match(card, /presentation === 'transport'\s*(?:\/\/[^\n]*\n\s*)*\?\s*'subagents\.providerFailureGroupTransport'/);
  for (const loc of ['locales/zh-CN.js', 'locales/en.js']) {
    const src = read(loc);
    assert.match(src, /'subagents\.providerFailureGroupTransport':/, `${loc} 缺 transport 标题键`);
    // 键文案不得宣称「服务商不可用 / provider unavailable」。
    const line = src.split('\n').find((l) => l.includes("'subagents.providerFailureGroupTransport':"));
    assert(!/服务商不可用|provider unavailable/i.test(line), `${loc} transport 文案冒充服务商宕机`);
  }
});

test('② 后台面板摘要行键链认 transport', () => {
  const bg = read('main/bgAgents.js');
  assert.match(bg, /group\.presentation === 'transport'\s*\n\s*\?\s*'subagents\.providerFailureGroupTransport'/);
});

test('③ transport 组保留「等待恢复」预期行', () => {
  const card = read('providerFailureStatus.js');
  assert.match(
    card,
    /presentation === 'availability' \|\| group\.presentation === 'unattributed' \|\| group\.presentation === 'transport'/,
  );
});
