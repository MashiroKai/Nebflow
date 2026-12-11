import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, rmSync, cpSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import {
  DESKTOP_LITE_THRESHOLD_BYTES,
  MOBILE_LITE_THRESHOLD_BYTES,
  resolveCodeTier,
  measureCodeByteSize,
  formatCodeByteSize,
} from '../../src/main/resources/web/js/codeTier.js';
import { runCanvasNoticeUnifyAudit } from '../check-canvas-notice-unify.mjs';

const REPO = resolve(fileURLToPath(new URL('../..', import.meta.url)));

test('codeTier: desktop (<512KiB full, >=512KiB lite) and mobile (<128KiB full, >=128KiB lite)', () => {
  assert.equal(DESKTOP_LITE_THRESHOLD_BYTES, 512 * 1024);
  assert.equal(MOBILE_LITE_THRESHOLD_BYTES, 128 * 1024);

  // Desktop boundary
  assert.equal(resolveCodeTier({ size: 512 * 1024 - 1 }, false), 'full');
  assert.equal(resolveCodeTier({ size: 512 * 1024 }, false), 'lite');
  assert.equal(resolveCodeTier({ size: 2 * 1024 * 1024 }, false), 'lite');

  // Mobile boundary
  assert.equal(resolveCodeTier({ size: 128 * 1024 - 1 }, true), 'full');
  assert.equal(resolveCodeTier({ size: 128 * 1024 }, true), 'lite');
  assert.equal(resolveCodeTier({ size: 240 * 1024 }, true), 'lite');

  // Overrides
  assert.equal(resolveCodeTier({ size: 2 * 1024 * 1024, forceFullMode: true }, false), 'full');
  assert.equal(resolveCodeTier({ size: 1024, liteMode: true }, false), 'lite');
  assert.equal(resolveCodeTier({ size: 2 * 1024 * 1024, liteMode: false }, true), 'full');
});

test('codeTier: measureCodeByteSize handles UTF-8 strings and explicit size', () => {
  assert.equal(measureCodeByteSize({ size: 12345, content: 'abc' }), 12345);
  assert.equal(measureCodeByteSize({ content: 'hello' }), 5);
  // Multi-byte CJK characters
  assert.equal(measureCodeByteSize({ content: '中文' }), 6);
  assert.equal(formatCodeByteSize(512 * 1024), '512 KB');
  assert.equal(formatCodeByteSize(1.5 * 1024 * 1024), '1.5 MB');
});

test('check-canvas-notice-unify: passes on repo and catches missing CN5 ViewerProtocol contract', () => {
  const res = runCanvasNoticeUnifyAudit(REPO);
  assert.equal(res.ok, true, `expected pass, got: ${res.violations.join('\n')}`);

  const tmp = mkdtempSync(join(tmpdir(), 'cn5-neg-'));
  try {
    mkdirSync(join(tmp, 'src/main/resources/web/js/viewers'), { recursive: true });
    mkdirSync(join(tmp, 'src/main/resources/web/css'), { recursive: true });
    mkdirSync(join(tmp, 'design-language/references/frontend'), { recursive: true });
    cpSync(join(REPO, 'src/main/resources/web/js/canvasNotify.js'), join(tmp, 'src/main/resources/web/js/canvasNotify.js'));
    cpSync(join(REPO, 'src/main/resources/web/css/canvasNotify.css'), join(tmp, 'src/main/resources/web/css/canvasNotify.css'));
    cpSync(join(REPO, 'design-language/references/frontend/canvas-notice-spec.md'), join(tmp, 'design-language/references/frontend/canvas-notice-spec.md'));
    writeFileSync(join(tmp, 'src/main/resources/web/js/fileViewers.js'), '// stripped protocol comment\nexport function renderFile() {}\n');

    const neg = runCanvasNoticeUnifyAudit(tmp);
    assert.equal(neg.ok, false);
    assert.ok(neg.violations.some((v) => v.includes('CN5:')), `expected CN5 violation, got: ${neg.violations.join('\n')}`);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});
