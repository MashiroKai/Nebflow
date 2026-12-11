import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';

const ROOT = path.resolve(import.meta.dirname, '..');
const JS_PATH = path.join(ROOT, 'src/main/resources/web/js/canvasNotes.js');
const CSS_PATH = path.join(ROOT, 'src/main/resources/web/css/split.css');

test('canvasNotes.js UI copy has zero explanatory/implementation text', () => {
  const src = fs.readFileSync(JS_PATH, 'utf8');
  const forbidden = [
    '点击空白即关',
    '侧车 JSON 独立保存',
    '导出带批注 Markdown',
    '当前筛选下暂无高亮或批注',
    '在正文中划选文字即可添加',
    'Enter 保存，Shift+Enter 换行',
    '文档笔记（高亮与批注）',
    '当前文档暂无可导出的高亮与批注',
    '已移除高亮与批注',
  ];
  for (const phrase of forbidden) {
    assert.equal(src.includes(phrase), false, `Forbidden explanatory text found: ${phrase}`);
  }
  assert.equal(src.includes('暂无笔记'), true, 'Expected minimal empty state "暂无笔记"');
  assert.equal(src.includes('<span>导出</span>'), true, 'Expected minimal export button label "导出"');
  assert.equal(src.includes('placeholder="添加批注…"'), true, 'Expected minimal composer placeholder');
});

test('split.css removes dead footer/hint rules and keeps compact popover layout', () => {
  const css = fs.readFileSync(CSS_PATH, 'utf8');
  const removedClasses = [
    '.cn-notes-pop-hint',
    '.cn-notes-pop-foot',
    '.cn-notes-foot-meta',
    '.cn-note-composer-hint',
  ];
  for (const cls of removedClasses) {
    assert.equal(css.includes(cls), false, `Dead CSS class still present: ${cls}`);
  }
  assert.equal(css.includes('.cn-notes-popover'), true);
  assert.equal(css.includes('.cn-notes-empty svg'), true);
});
