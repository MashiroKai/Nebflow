import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT = fileURLToPath(new URL('../check-cross-platform.mjs', import.meta.url));

function makeFixture() {
  const root = mkdtempSync(join(tmpdir(), 'xp-gate-'));
  mkdirSync(join(root, 'scripts'), { recursive: true });
  mkdirSync(join(root, 'src', 'test', 'scala'), { recursive: true });
  return root;
}

function runGate(root) {
  try {
    const stdout = execFileSync(process.execPath, [SCRIPT, '--root', root, '--json'], { encoding: 'utf8' });
    return { status: 0, data: JSON.parse(stdout) };
  } catch (err) {
    return { status: err.status ?? 1, data: JSON.parse(err.stdout || '{}') };
  }
}

test('check-cross-platform passes on clean fixture', () => {
  const root = makeFixture();
  try {
    writeFileSync(join(root, 'scripts', 'ok.mjs'), 'export const p = process.platform;\n');
    const res = runGate(root);
    assert.equal(res.status, 0);
    assert.equal(res.data.violationCount, 0);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('check-cross-platform negative control: rejects unexempted platform violations', () => {
  const root = makeFixture();
  try {
    writeFileSync(
      join(root, 'scripts', 'bad.mjs'),
      "const jdk = '/Library/Java/JavaVirtualMachines/temurin-23.jdk/Contents/Home/bin/java';\n" +
      'const uid = process.getuid();\n' +
      "const eq = relative(a, b) === 'js/dropdown.js';\n"
    );
    writeFileSync(join(root, 'scripts', 'bad.py'), 'import pwd\n');
    writeFileSync(
      join(root, 'src', 'test', 'scala', 'BadSpec.scala'),
      'if !isWindows then\n  assert(true)\n'
    );
    const res = runGate(root);
    assert.equal(res.status, 1);
    const rules = new Set(res.data.violations.map((v) => v.rule));
    assert.ok(rules.has('XP01_HARDCODED_MAC_JDK'));
    assert.ok(rules.has('XP02_BARE_POSIX_UID'));
    assert.ok(rules.has('XP03_BARE_POSIX_PY_MOD'));
    assert.ok(rules.has('XP04_SILENT_OS_TEST_SKIP'));
    assert.ok(rules.has('XP05_UNNORMALIZED_PATH_EQ'));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('check-cross-platform rejects stale exemptions (ratchet down)', () => {
  const root = makeFixture();
  try {
    writeFileSync(
      join(root, 'scripts', 'check-cross-platform.exemptions.json'),
      JSON.stringify({
        version: 1,
        exemptions: [{ file: 'scripts/missing.py', rule: 'XP03_BARE_POSIX_PY_MOD', maxCount: 1 }]
      })
    );
    const res = runGate(root);
    assert.equal(res.status, 1);
    assert.equal(res.data.staleCount, 1);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
