import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { runCanvasNoticeUnifyAudit } from '../check-canvas-notice-unify.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, '..', '..');

function makeFixtureRoot() {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'canvas-notice-unify-'));
  fs.mkdirSync(path.join(dir, 'src/main/resources/web/js/viewers'), { recursive: true });
  fs.mkdirSync(path.join(dir, 'src/main/resources/web/css'), { recursive: true });
  fs.mkdirSync(path.join(dir, 'design-language/references/frontend'), { recursive: true });

  fs.writeFileSync(
    path.join(dir, 'src/main/resources/web/js/canvasNotify.js'),
    [
      'export function publish() {}',
      'export function dismiss() {}',
      'export function dismissKind() {}',
      'export function hasNotice() {}',
      'export function renderCanvasError() {}',
      'export function initCanvasNotify() {}',
    ].join('\n'),
  );
  fs.writeFileSync(
    path.join(dir, 'src/main/resources/web/css/canvasNotify.css'),
    '.cnx-pill {} .cnx-slot-top {} .cnx-slot-bottom {} .cnx-inline-wrap {}',
  );
  fs.writeFileSync(
    path.join(dir, 'design-language/references/frontend/canvas-notice-spec.md'),
    '# spec\n',
  );
  return dir;
}

test('repo passes canvas-notice-unify audit with zero violations', () => {
  const res = runCanvasNoticeUnifyAudit(REPO_ROOT);
  assert.equal(res.ok, true, res.violations.join('\n'));
  assert.equal(res.violations.length, 0);
});

test('negative: blocks PDF viewer bare .canvas-error + Cannot display regression', () => {
  const root = makeFixtureRoot();
  try {
    fs.writeFileSync(
      path.join(root, 'src/main/resources/web/js/viewers/pdf.js'),
      'wrap.innerHTML = `<div class="canvas-error">Cannot display PDF: oops</div>`;',
    );
    const res = runCanvasNoticeUnifyAudit(root);
    assert.equal(res.ok, false);
    assert.ok(res.violations.some((v) => v.includes('CN2') && v.includes('pdf.js')));
    assert.ok(res.violations.some((v) => v.includes('CN3') && v.includes('pdf.js')));
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('negative: blocks hardcoded red error color and private .notice-card in viewers', () => {
  const root = makeFixtureRoot();
  try {
    fs.writeFileSync(
      path.join(root, 'src/main/resources/web/js/viewers/docx.js'),
      'const s = "color: #d93025"; pane.innerHTML = `<div class="notice-card">fallback</div>`;',
    );
    const res = runCanvasNoticeUnifyAudit(root);
    assert.equal(res.ok, false);
    assert.ok(res.violations.some((v) => v.includes('CN3') && v.includes('硬编码报错红字')));
    assert.ok(res.violations.some((v) => v.includes('CN3') && v.includes('notice-card')));
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test('negative: blocks missing canvas-viewer-safe-top on cuWatch takeover-viewport', () => {
  const root = makeFixtureRoot();
  try {
    fs.writeFileSync(
      path.join(root, 'src/main/resources/web/js/viewers/cuWatch.js'),
      'const viewport = document.createElement("div"); viewport.className = "takeover-viewport";',
    );
    const res = runCanvasNoticeUnifyAudit(root);
    assert.equal(res.ok, false);
    assert.ok(res.violations.some((v) => v.includes('CN4') && v.includes('cuWatch.js')));
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});
