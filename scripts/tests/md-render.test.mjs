import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';

async function load(delegate = 'undefined') {
  const file = new URL('../../src/main/resources/web/js/mdRender.js', import.meta.url);
  const source = await readFile(file, 'utf8');
  const stub = `const utils = { renderMarkdownWithMath: ${delegate} };`;
  return import(`data:text/javascript,${encodeURIComponent(source.replace(/^import \* as utils from '\.\/utils\.js';$/m, stub))}`);
}

test('validates input and rejects unknown keys and callbacks', async () => {
  const { renderMarkdown } = await load();
  assert.throws(() => renderMarkdown(5), TypeError);
  assert.throws(() => renderMarkdown('x', { unknown: true }), /unknown/);
  assert.throws(() => renderMarkdown('x', { stream: () => {} }), TypeError);
});

test('missing shared renderer returns escaped text', async () => {
  const { renderMarkdown } = await load();
  assert.equal(renderMarkdown('<script>x</script>'), '&lt;script&gt;x&lt;/script&gt;');
});

test('forwards frozen normalized options to shared renderer', async () => {
  const { renderMarkdown } = await load('(source, voice, options) => JSON.stringify({source, voice, options, frozen: Object.isFrozen(options)})');
  const result = JSON.parse(renderMarkdown('x', { parseVoice: false, stream: true, report: true, cache: false, security: 'external' }));
  assert.deepEqual(result, { source: 'x', voice: false, options: { stream: true, report: true, cache: false, safe: true }, frozen: true });
});
