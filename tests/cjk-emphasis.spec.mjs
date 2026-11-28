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
]) {
  assert.equal(base.parseInline(input), input, 'baseline must reproduce');
  assert.equal(render(input), expected, input);
}
console.log('CJK emphasis and baseline differential: PASS');
