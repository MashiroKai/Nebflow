import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
const script = fileURLToPath(new URL('../check-markdown-contract.mjs', import.meta.url));
test('direct parser, imported alias, and handwritten markup are red independently; removal is green', () => {
  const dir = mkdtempSync(join(tmpdir(), 'md-contract-'));
  try {
    const fixture = resolve(dir, 'caller.js');
    const run = (...args) => spawnSync(process.execPath, [script, '--root', dir, ...args], { encoding: 'utf8' });
    for (const input of [
      'marked.parse(text);',
      "import { renderMarkdownWithMath as md } from './utils.js'; md(text);",
      "function markdown(text) { return text.replace(/x/g, '<strong>x</strong>'); }",
    ]) {
      writeFileSync(fixture, input);
      const result = run();
      assert.equal(result.status, 1, result.stdout + result.stderr);
      assert.match(result.stdout, /caller\.js:1:/);
      assert.equal(run('--report').status, 0);
    }
    writeFileSync(fixture, 'const text = "ordinary text";');
    assert.equal(run().status, 0);
  } finally { rmSync(dir, { recursive: true, force: true }); }
});
