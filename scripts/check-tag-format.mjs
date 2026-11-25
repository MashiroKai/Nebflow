#!/usr/bin/env node
// Release tags are v + VERSION; installer mirror paths remain bare versions.
import { readFileSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const workflows = ['.github/workflows/release.yml', '.github/workflows/auto-release.yml'];
const forms = [
  ['tag-exists probe', 'grep -q "^v${{ steps.version.outputs.version }}$"'],
  ['tag creation', 'git tag "v${{ needs.build-jar.outputs.version }}"'],
  ['tag push', 'refs/tags/v${{ needs.build-jar.outputs.version }}'],
  ['Release tag_name', 'tag_name: "v${{ needs.build-jar.outputs.version }}"'],
];
let failures = 0;
for (const path of workflows) {
  const text = readFileSync(join(root, path), 'utf8');
  for (const [label, form] of forms) {
    const count = text.split(form).length - 1;
    if (count !== 1) { console.log(`FAIL: ${path}: ${label} expected once, got ${count}`); failures++; }
    else console.log(`OK: ${path}: ${label}`);
  }
}
for (const path of ['release/install.sh', 'release/install.ps1']) {
  const text = readFileSync(join(root, path), 'utf8');
  if (/\/v\$(?:\{VERSION\}|Version)(?![0-9A-Za-z_])/.test(text)) {
    console.log(`FAIL: ${path}: mirror version path must remain unprefixed`); failures++;
  } else console.log(`OK: ${path}: mirror paths remain unprefixed`);
}
console.log(failures ? `FAILED: ${failures} assertions` : 'PASS: release tags use v + VERSION');
process.exitCode = failures ? 1 : 0;
