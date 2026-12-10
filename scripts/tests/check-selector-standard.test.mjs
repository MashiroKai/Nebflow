import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { spawnSync } from 'node:child_process';

const REPO_ROOT = resolve(import.meta.dirname, '..', '..');
const SCRIPT = join(REPO_ROOT, 'scripts', 'check-selector-standard.mjs');

function runGate(rootDir) {
  return spawnSync(process.execPath, [SCRIPT, '--root', rootDir], {
    encoding: 'utf8',
    timeout: 15_000,
  });
}

function makeFixtureRoot({ glassCss, jsBody }) {
  const dir = mkdtempSync(join(tmpdir(), 'selector-std-'));
  mkdirSync(join(dir, 'design-language', 'references', 'frontend'), { recursive: true });
  mkdirSync(join(dir, 'src', 'main', 'resources', 'web', 'css'), { recursive: true });
  mkdirSync(join(dir, 'src', 'main', 'resources', 'web', 'js'), { recursive: true });

  writeFileSync(
    join(dir, 'design-language', 'references', 'frontend', 'selector-standard-spec.md'),
    '---\nstatus: active\n---\ncreateStandSelect .stand-select-menu .composer-model-menu\n',
  );
  writeFileSync(
    join(dir, 'design-language', 'README.md'),
    'selector-standard-spec.md check-selector-standard.mjs\n',
  );
  writeFileSync(
    join(dir, 'design-language', 'references', 'frontend', 'ui-kit-spec.md'),
    'selector-standard-spec.md\n',
  );
  writeFileSync(join(dir, 'src', 'main', 'resources', 'web', 'css', 'glass.css'), glassCss);
  writeFileSync(join(dir, 'src', 'main', 'resources', 'web', 'js', 'sample.js'), jsBody);
  return dir;
}

const SOLID_GLASS_CSS = `.stand-select-menu,
.composer-model-menu {
  background: var(--ds-surface);
  -webkit-backdrop-filter: none;
  backdrop-filter: none;
  border: 1px solid var(--ds-border);
}`;

test('check-selector-standard passes on real repository', () => {
  const res = runGate(REPO_ROOT);
  assert.equal(res.status, 0, res.stderr || res.stdout);
  assert.match(res.stdout, /PASS selector-standard/);
});

test('check-selector-standard blocks custom checkbox multi-select popover (negative)', () => {
  const dir = makeFixtureRoot({
    glassCss: SOLID_GLASS_CSS,
    jsBody: 'const html = `<label class="plugins-project-chip"><input type="checkbox" data-project-checkbox value="stand"></label>`;\n',
  });
  try {
    const res = runGate(dir);
    assert.equal(res.status, 1);
    assert.match(res.stderr, /SS3/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('check-selector-standard blocks custom single-select chevron/listbox (negative)', () => {
  const dir = makeFixtureRoot({
    glassCss: SOLID_GLASS_CSS,
    jsBody: 'const btn = `<button class="cal-pill" aria-haspopup="listbox">2026年 ▾</button>`;\nconst box = document.createElement("div"); box.className = "cal-pill-listbox";\n',
  });
  try {
    const res = runGate(dir);
    assert.equal(res.status, 1);
    assert.match(res.stderr, /SS4/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('check-selector-standard blocks translucent glass-bg on selector menus (negative)', () => {
  const dir = makeFixtureRoot({
    glassCss: `.stand-select-menu,\n.composer-model-menu {\n  background: var(--glass-bg);\n  backdrop-filter: var(--nf-glass-input-filter);\n}\n`,
    jsBody: 'export const ok = true;\n',
  });
  try {
    const res = runGate(dir);
    assert.equal(res.status, 1);
    assert.match(res.stderr, /SS2/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
