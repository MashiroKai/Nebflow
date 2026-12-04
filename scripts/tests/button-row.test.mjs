import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, cpSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';

const ROOT = fileURLToPath(new URL('../..', import.meta.url));
const SCRIPT = join(ROOT, 'scripts', 'check-button-row.mjs');

function makeTempCopy() {
  const dir = mkdtempSync(join(tmpdir(), 'button-row-test-'));
  mkdirSync(join(dir, 'design-language', 'references', 'frontend'), { recursive: true });
  cpSync(
    join(ROOT, 'design-language', 'references', 'frontend', 'button-row-spec.md'),
    join(dir, 'design-language', 'references', 'frontend', 'button-row-spec.md'),
  );
  mkdirSync(join(dir, 'scripts'), { recursive: true });
  cpSync(join(ROOT, 'scripts', 'button-row-baseline.json'), join(dir, 'scripts', 'button-row-baseline.json'));
  cpSync(join(ROOT, 'src', 'main', 'resources', 'web'), join(dir, 'src', 'main', 'resources', 'web'), { recursive: true });
  return dir;
}

test('check-button-row passes on current repo', () => {
  const out = execFileSync(process.execPath, [SCRIPT, '--json'], { encoding: 'utf8' });
  const json = JSON.parse(out);
  assert.equal(json.ok, true);
  assert.equal(json.failures.length, 0);
  assert.ok(json.scannedTotal >= 60);
});

test('BR2 catches border on .ds-btn-row__item in CSS copy', () => {
  const dir = makeTempCopy();
  try {
    const cssPath = join(dir, 'src', 'main', 'resources', 'web', 'css', 'design-system.css');
    writeFileSync(cssPath, readFileSync(cssPath, 'utf8') + '\n.ds-btn-row__item { border: 1px solid var(--ds-border); }\n');
    let failed = false;
    try {
      execFileSync(process.execPath, [SCRIPT, '--json'], {
        env: { ...process.env, BUTTON_ROW_ROOT: dir },
        encoding: 'utf8',
      });
    } catch (e) {
      failed = true;
      const json = JSON.parse(e.stdout);
      assert.equal(json.ok, false);
      assert.ok(json.failures.some((f) => f.startsWith('BR2:')));
    }
    assert.equal(failed, true);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('BR4 catches new unbaselined side-by-side button group in JS copy', () => {
  const dir = makeTempCopy();
  try {
    const jsPath = join(dir, 'src', 'main', 'resources', 'web', 'js', 'newPanelProbe.js');
    writeFileSync(jsPath, 'export const html = `<div class="new-unmigrated-row"><button>A</button><button>B</button></div>`;\n');
    let failed = false;
    try {
      execFileSync(process.execPath, [SCRIPT, '--json'], {
        env: { ...process.env, BUTTON_ROW_ROOT: dir },
        encoding: 'utf8',
      });
    } catch (e) {
      failed = true;
      const json = JSON.parse(e.stdout);
      assert.equal(json.ok, false);
      assert.ok(json.failures.some((f) => f.startsWith('BR4:') && f.includes('.new-unmigrated-row')));
    }
    assert.equal(failed, true);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('BR5 catches inline border style inside .ds-btn-row', () => {
  const dir = makeTempCopy();
  try {
    const jsPath = join(dir, 'src', 'main', 'resources', 'web', 'js', 'newInlineProbe.js');
    writeFileSync(jsPath, 'export const html = `<div class="ds-btn-row"><button style="border: 1px solid red">A</button><button>B</button></div>`;\n');
    let failed = false;
    try {
      execFileSync(process.execPath, [SCRIPT, '--json'], {
        env: { ...process.env, BUTTON_ROW_ROOT: dir },
        encoding: 'utf8',
      });
    } catch (e) {
      failed = true;
      const json = JSON.parse(e.stdout);
      assert.equal(json.ok, false);
      assert.ok(json.failures.some((f) => f.startsWith('BR5:')));
    }
    assert.equal(failed, true);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
