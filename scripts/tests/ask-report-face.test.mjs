// ask-report-face.test.mjs — 等级泄露修复批（2026-12-11，作者裁定②「temp / ask
// 补注入」）· ask 显示面红测。
//
// 判据（作者裁定：temp / ask 显示面**绝不裸露** `<report>` 标签）：
//   AF-1 平衡块 ⇒ 只显块内正文（标签零暴露，与主会话可见面同裁定）。
//   AF-2 无块 ⇒ 源文本原样（ask 面零块合法形态：不吞文、不空泡）。
//   AF-3 流式中间态（已出现标签未配平）⇒ 先不吐裸标签（配平后照常落地）。
//   AF-4 终态散标签 ⇒ 源文本原样（渲染管线先把散标签转义，绝不吞段）。
//   AF-5 接线：ask 面唯一 HTML 落点 setMarkdownHtml 必须经该可见面收敛；提取器
//        必须来自 utils.js 单点（本文件不写第二套解析）。
//
// 载体：node 直跑——被测代码从**真实源文件**取出（同 scripts/test-output-block.mjs
// 形态：不抄副本，改产品源本测即红）。
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const utilsSrc = readFileSync('src/main/resources/web/js/utils.js', 'utf8');
const askSrc = readFileSync('src/main/resources/web/js/askDialog.js', 'utf8');

function grab(src, re, name) {
  const m = re.exec(src);
  assert.ok(m, `${name}: not found in the module source`);
  return m[0];
}

// 真实提取器（utils.js 单点）——与 scripts/test-output-block.mjs 同一装配法。
const rePairSrc = grab(utilsSrc, /const RE_OUTPUT_PAIR = .*;/, 'RE_OUTPUT_PAIR');
const maskSrc = grab(utilsSrc, /function _maskCodeFences\(text\) \{[\s\S]*?\n\}/, '_maskCodeFences');
const balOnSrc = grab(utilsSrc, /function _outputTagsBalancedOn\(masked\) \{[\s\S]*?\n\}/, '_outputTagsBalancedOn');
const extractSrc = grab(utilsSrc, /export function extractOutputInner\(text\) \{[\s\S]*?\n\}/, 'extractOutputInner');
const faceSrc = grab(askSrc, /function reportFaceText\(text, streaming\) \{[\s\S]*?\n\}/, 'reportFaceText');

const factory = new Function(
  rePairSrc + '\n' + maskSrc + '\n' + balOnSrc + '\n' + extractSrc.replace('export ', '') + '\n' +
    faceSrc + '\nreturn { extractOutputInner, reportFaceText };'
);
const { extractOutputInner, reportFaceText } = factory(undefined);

test('AF-1 balanced block ⇒ block body only (no tag ever reaches the ask bubble)', () => {
  assert.equal(reportFaceText('过程叙述\n<report>结论：已修复</report>\n尾述', false), '结论：已修复');
  assert.equal(reportFaceText('<report>A</report>\n<report>B</report>', false), 'A\n\nB');
  assert.equal(reportFaceText('<report></report>', false), '', 'an empty pair renders as nothing (block is complete)');
});

test('AF-2 no block ⇒ the source text verbatim (ask zero-block is a legitimate form)', () => {
  const plain = '这份文档讲的是缓存失效，与 report 块无关。\n\n第二段照常可见。';
  assert.equal(reportFaceText(plain, false), plain);
  assert.equal(reportFaceText('', false), '');
  assert.equal(reportFaceText(null, false), '');
});

test('AF-3 streaming with an unbalanced pair hides the partial tags (never a bare `<report>`)', () => {
  assert.equal(reportFaceText('先说一句 <report>正文还在流', true), '');
  assert.equal(reportFaceText('先说一句', true), '先说一句', 'no tags yet ⇒ ordinary streaming text');
  assert.equal(reportFaceText('<report>完整</report>', true), '完整', 'a completed pair streams its body');
});

test('AF-4 terminal stray tags ⇒ source text passed through (the pipeline escapes them, nothing is swallowed)', () => {
  assert.equal(reportFaceText('散标签 <report> 没有闭合', false), '散标签 <report> 没有闭合');
});

test('AF-5 wiring: the single HTML landing point funnels through this face and the extractor stays single-source', () => {
  assert.match(
    askSrc,
    /function setMarkdownHtml\(node, text, streaming\) \{\n(?:.*\n)*?\s+const src = reportFaceText\(text, streaming\);/,
    'setMarkdownHtml must derive its source text from reportFaceText (one landing point, no second renderer)'
  );
  assert.match(
    askSrc,
    /import \{[^}]*extractOutputInner[^}]*\} from '\.\/utils\.js';/,
    'the extractor must come from utils.js (single implementation, no second parser)'
  );
  assert.equal(
    (askSrc.match(/reportFaceText\(/g) || []).length,
    2,
    'exactly one definition + one call site (no scattered duplicates)'
  );
  // 反向钉：ask 面没有第二份手写标签文本。
  assert.doesNotMatch(askSrc, /'<report>'|"<report>"/, 'no hand-written tag literal outside the extractor');
});

void extractOutputInner;
