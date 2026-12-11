import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { runSegmentedSwitchBarAudit } from '../check-segmented-switch-bar.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');

test('runSegmentedSwitchBarAudit passes on the real repository', () => {
  const res = runSegmentedSwitchBarAudit(ROOT);
  assert.equal(res.ok, true, `Expected 0 violations, got: ${res.violations.join('; ')}`);
  assert.ok(res.checkedCount >= 10);
});

test('runSegmentedSwitchBarAudit rejects retired parallel switch bar CSS regression', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'seg-bar-audit-'));
  try {
    const copy = (rel) => {
      const dst = path.join(tmp, rel);
      fs.mkdirSync(path.dirname(dst), { recursive: true });
      fs.copyFileSync(path.join(ROOT, rel), dst);
    };
    for (const rel of [
      'design-language/references/frontend/segmented-switch-bar-spec.md',
      'src/main/resources/web/css/ui-kit.css',
      'src/main/resources/web/js/uiKit.js',
      'src/main/resources/web/js/sidebar/providerPanel.js',
      'src/main/resources/web/js/userMemoryEntry.js',
      'src/main/resources/web/js/botMode.js',
      'src/main/resources/web/js/usageDashboard.js',
      'src/main/resources/web/js/changeQueuePanel.js',
      'src/main/resources/web/css/botMode.css',
      'src/main/resources/web/css/usage.css',
      'src/main/resources/web/css/changeQueuePanel.css',
    ]) copy(rel);

    fs.appendFileSync(
      path.join(tmp, 'src/main/resources/web/css/botMode.css'),
      '\n.spm-tabs { display: inline-flex; }\n',
    );
    const res = runSegmentedSwitchBarAudit(tmp);
    assert.equal(res.ok, false);
    assert.ok(res.violations.some((v) => v.includes('botMode.css')));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
