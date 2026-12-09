import test from 'node:test';
import assert from 'node:assert/strict';
import { toPreviewPlainText } from '../../src/main/resources/web/js/chat/previewPlainText.js';

test('expanded quote block renders short name cleanly without raw markers', () => {
  const onlyQuote =
    '[引用 · 收工令 · 来自 作者 · 2026-12-09 22:26 · 共 3 字]\n先到这\n[引用结束 · 4127caaf-000004 · 共 3 字]';
  assert.equal(toPreviewPlainText(onlyQuote), '[引用: 收工令]');

  const withReply = `${onlyQuote}\n收到，明天继续。`;
  assert.equal(toPreviewPlainText(withReply), '[引用: 收工令] 收到，明天继续。');
});

test('unresolved quote marker with space or pipe extracts short name and strips diagnostic', () => {
  const spaceBad =
    '[引用未能解析：{{msg:4127caaf-000004 收工令}}] 原因：格式残缺——牌面核心格式不符：须 `msg:` + 8 位小写十六进制会话短码 + `-` + 6 位序号（可选 `|短名`，短名 1-40 字、禁花括号/竖线/换行）。请让发送方按「双花括号 + msg:sid8-seq6」重写。 收工。';
  const out1 = toPreviewPlainText(spaceBad);
  assert.equal(out1, '[引用: 收工令] 收工。');
  assert.ok(!out1.includes('{{msg:'));
  assert.ok(!out1.includes('引用未能解析'));

  const pipeBad = '[引用未能解析：{{msg:4127caaf-000004|收工令}}] 原因：映射缺失';
  assert.equal(toPreviewPlainText(pipeBad), '[引用: 收工令]');

  const noShort = '[引用未能解析：{{msg:4127caaf-000004}}] 原因：格式残缺';
  assert.equal(toPreviewPlainText(noShort), '[引用消息]');
});

test('truncated msg tokens and unresolved diagnostics do not leak raw syntax', () => {
  const cutUnresolved =
    '[引用未能解析：{{msg:4127caaf-000004 收工令}}] 原因：格式残缺——牌面核心格式不符：须 `msg:` + 8 位小写';
  assert.equal(toPreviewPlainText(cutUnresolved), '[引用: 收工令]');

  const cutBareMsg = '请看 {{msg:4127caaf';
  assert.equal(toPreviewPlainText(cutBareMsg), '请看');

  const cutNamedMsg = '请看 {{msg:4127caaf-000004|收工令';
  assert.equal(toPreviewPlainText(cutNamedMsg), '请看 [引用: 收工令]');
});

test('delegate and takeover tokens render readable text', () => {
  assert.equal(toPreviewPlainText('已派发 {{delegate:del-123|任务名}} 请等待'), '已派发 任务名 请等待');
  assert.equal(toPreviewPlainText('查看 {{delegate:del-123}}'), '查看 [任务]');
  assert.equal(toPreviewPlainText('请处理 {{takeover:corr-999}}'), '请处理 [浏览器接管]');
});

test('report, details, and inline HTML tags are sanitized properly', () => {
  const raw =
    '过程说明<details><summary>思考</summary>内部推理</details><report><span style="color:red">最终结论</span>：**全部通过** 🎉</report>';
  assert.equal(toPreviewPlainText(raw), '最终结论：全部通过 🎉');
});

test('markdown syntax (headings, bold, italic, strike, code, fences, links, images, lists, tables) is stripped', () => {
  assert.equal(toPreviewPlainText('# 一级标题\n**粗体** *斜体* __下划线__ ~~删除~~ `code`'), '一级标题 粗体 斜体 下划线 删除 code');
  assert.equal(toPreviewPlainText('点击 [文档](https://example.com) 和 ![截图](https://a.png)'), '点击 文档 和 [图片]');
  assert.equal(toPreviewPlainText('> 引用内容\n- 列表一\n1. 列表二'), '引用内容 列表一 列表二');
  assert.equal(toPreviewPlainText('```mermaid\ngraph TD\nA-->B\n```'), '[图表]');
  assert.equal(toPreviewPlainText('```uicard\n{"type":"kv"}\n```'), '[卡片]');
  assert.equal(toPreviewPlainText('```js\nconst x = 1;\n```'), 'const x = 1;');
  assert.equal(toPreviewPlainText('| 类别 | 工具 |\n|---|---|\n| 核心 | `Mail` |'), '类别 工具 核心 Mail');
});
