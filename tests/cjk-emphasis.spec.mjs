import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { execFileSync } from 'node:child_process';
import vm from 'node:vm';
import { readFileSync } from 'node:fs';
const utils = readFileSync(new URL('../src/main/resources/web/js/utils.js', import.meta.url), 'utf8');
const tokenizerSource = utils.match(/function createCjkEmphasisTokenizer\(marked\) \{[\s\S]*?\n\}/)?.[0];
assert.ok(tokenizerSource, 'production tokenizer must exist');
const createCjkEmphasisTokenizer = vm.runInNewContext(`(${tokenizerSource})`);

const require = createRequire(import.meta.url);
const path = 'src/main/resources/web/vendor/marked.min.js';
const current = require('../' + path);
const code = execFileSync('git', ['show', 'c23653344:' + path], { encoding: 'utf8' });
const context = { module: { exports: {} }, exports: {} };
context.exports = context.module.exports;
vm.runInNewContext(code, context);
const base = context.module.exports;
const render = (text) => current.parseInline(text, createCjkEmphasisTokenizer
  ? { tokenizer: createCjkEmphasisTokenizer(current) } : {});
const controls = ['a**b**c', '2**3**4', 'a__b__c', '*word*', '**word**', '_word_', '__word__', '\\*escaped\\*', '`**code**`', '**word** text', '**outer *inner***', 'a **b** c', '***nested***', 'a _ b _ c'];
for (const text of controls) assert.equal(render(text), base.parseInline(text), text);
for (const [input, expected] of [
  ['**结论：**谱族登记', '<strong>结论：</strong>谱族登记'],
  ['**注意。**正文', '<strong>注意。</strong>正文'],
  ['**「假装这是一本会动的印刷漫画」**。', '<strong>「假装这是一本会动的印刷漫画」</strong>。'],
  ['这是**「假装这是一本会动的印刷漫画」**。', '这是<strong>「假装这是一本会动的印刷漫画」</strong>。'],
  ['比如**「假装这是一本会动的印刷漫画」**，', '比如<strong>「假装这是一本会动的印刷漫画」</strong>，'],
  ['说：**「假装这是一本会动的印刷漫画」**。', '说：<strong>「假装这是一本会动的印刷漫画」</strong>。'],
  ['*「假装这是一本会动的印刷漫画」*。', '<em>「假装这是一本会动的印刷漫画」</em>。'],
  ['这是*「假装这是一本会动的印刷漫画」*。', '这是<em>「假装这是一本会动的印刷漫画」</em>。'],
  ['***「假装」***。', '<em><strong>「假装」</strong></em>。'],
  ['这是***「假装」***。', '这是<em><strong>「假装」</strong></em>。'],
  ['**「*斜体*」**。', '<strong>「<em>斜体</em>」</strong>。'],
  ['这是**「*斜体*」**。', '这是<strong>「<em>斜体</em>」</strong>。'],
  ['**『测试』**、', '<strong>『测试』</strong>、'],
  ['是**『测试』**、', '是<strong>『测试』</strong>、'],
  ['**“测试”**的', '<strong>“测试”</strong>的'],
  ['是**“测试”**的', '是<strong>“测试”</strong>的'],
  ['**（测试）**：', '<strong>（测试）</strong>：'],
  ['是**（测试）**：', '是<strong>（测试）</strong>：'],
  ['**【测试】**', '<strong>【测试】</strong>'],
  ['是**【测试】**', '是<strong>【测试】</strong>'],
  ['**《测试》**', '<strong>《测试》</strong>'],
  ['是**《测试》**', '是<strong>《测试》</strong>'],
  ['先**「A」**再**「B」**。', '先<strong>「A」</strong>再<strong>「B」</strong>。'],
  ['这是**"测试"**。', '这是<strong>&quot;测试&quot;</strong>。'],
  ['***结论：***正文', '<em><strong>结论：</strong></em>正文'],
]) {
  assert.equal(render(input), expected, input);
}
// Non-interference: code, HTML attributes, URLs must remain untouched.
const renderFull = (text) => current.parse(text, { headerIds: false, tokenizer: createCjkEmphasisTokenizer(current) });
assert.equal(render('`**「假装」**。`'), '<code>**「假装」**。</code>');
assert.equal(renderFull('```\n**「假装」**。\n```'), '<pre><code>**「假装」**。\n</code></pre>\n');
assert.equal(render('<span data-x="**「假装」**">ok</span>'), '<span data-x="**「假装」**">ok</span>');
assert.equal(render('https://example.com/a*b*c'), '<a href="https://example.com/a*b*c">https://example.com/a*b*c</a>');
console.log('CJK emphasis and baseline differential: PASS');
