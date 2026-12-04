import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import vm from 'node:vm';
import test from 'node:test';

const chatSource = readFileSync(new URL('../src/main/resources/web/js/chat.js', import.meta.url), 'utf8');

function loadToolDetailHelpers() {
  const start = chatSource.indexOf('const TOOL_LINE_DETAIL = [');
  const fieldsStart = chatSource.indexOf('function toolLineDetailFields', start);
  const textStart = chatSource.indexOf('function toolLineDetailText', fieldsStart);
  const textEnd = chatSource.indexOf('\n}', textStart) + 2;
  assert.notEqual(start, -1, 'tool detail config exists');
  assert.notEqual(fieldsStart, -1, 'tool detail field helper exists');
  assert.notEqual(textStart, -1, 'tool detail text helper exists');
  assert(textEnd > textStart, 'tool detail text helper boundary exists');
  const source = chatSource.slice(start, textEnd);
  const context = {
    extractFieldValueFromPartialJson: (json, field) => {
      const value = JSON.parse(json)[field];
      return value == null ? null : { value: String(value) };
    },
    toolLineDetailOneLine: value => String(value).split('\\n')[0].trim(),
  };
  vm.runInNewContext(`${source}\nglobalThis.result = { TOOL_LINE_DETAIL, TOOL_LINE_DETAIL_DEFAULT_FIELDS, toolLineDetailFields, toolLineDetailText };`, context);
  return context.result;
}

test('legacy MultiEdit transcript cards retain their file-path detail rendering', () => {
  const { toolLineDetailFields, toolLineDetailText } = loadToolDetailHelpers();
  assert.deepEqual(Array.from(toolLineDetailFields('MultiEdit')), ['command', 'file_path', 'path', 'url', 'pattern', 'query', 'task', 'to', 'id', 'name']);
  const legacyCall = { file_path: 'D:/archive/old.txt', edits: [{ old_string: 'a', new_string: 'b' }] };
  const renderedDetail = toolLineDetailText('MultiEdit', JSON.stringify(legacyCall));
  assert.equal(renderedDetail, 'D:/archive/old.txt');
  assert.equal(toolLineDetailFields('Edit')[0], 'file_path');
});
