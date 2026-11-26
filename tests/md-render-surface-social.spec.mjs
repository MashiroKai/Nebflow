import { spawnSync } from 'node:child_process';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
const result = spawnSync(process.execPath, ['scripts/md-render-matrix/capture.mjs', '--surface', 'social', '--web-root', process.env.WEB_ROOT || 'src/main/resources/web', '--out', mkdtempSync(join(tmpdir(), 'md-social-spec-')), '--require-entry'], {stdio:'inherit', env:process.env});
if (result.status !== 0) process.exit(result.status || 1);
