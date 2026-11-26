import { spawnSync } from 'node:child_process';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
for (const surface of ['report', 'archive']) {
  const result = spawnSync(process.execPath, ['scripts/md-render-matrix/capture.mjs', '--surface', surface, '--web-root', process.env.WEB_ROOT || 'src/main/resources/web', '--out', mkdtempSync(join(tmpdir(), 'md-report-spec-')), '--require-entry'], {stdio:'inherit', env:process.env});
  if (result.status !== 0) process.exit(result.status || 1);
}
