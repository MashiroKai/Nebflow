#!/usr/bin/env node
// Release tags are v + VERSION; installer mirror paths remain bare versions.
import { readFileSync } from 'node:fs';
import { execFileSync } from 'node:child_process';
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
// Fail closed on new tag-producing expressions: additions require explicit review.
const surfaces = [...workflows, '.gitlab-ci.yml', 'ops/release.sh', 'packaging/upload-release-assets.sh'];
const allowed = {
  '.github/workflows/release.yml': [/^git tag "v\$\{\{ needs\.build-jar\.outputs\.version \}\}"$/, /^git push origin "refs\/tags\/v\$\{\{ needs\.build-jar\.outputs\.version \}\}"$/, /^tag_name: "v\$\{\{ needs\.build-jar\.outputs\.version \}\}"$/],
  '.github/workflows/auto-release.yml': [/^git tag "v\$\{\{ needs\.build-jar\.outputs\.version \}\}"$/, /^git push origin "refs\/tags\/v\$\{\{ needs\.build-jar\.outputs\.version \}\}"$/, /^tag_name: "v\$\{\{ needs\.build-jar\.outputs\.version \}\}"$/],
  '.gitlab-ci.yml': [/^export TAG="v\$\{VERSION\}"$/, /^git tag "\$TAG"$/, /^git push "\$PUSH_URL" "refs\/tags\/\$TAG" /, /^BODY=\$\(python3 -c .*"tag_name": os\.environ\["TAG"\]/],
  'ops/release.sh': [/^tag="\$\{TAG_NAME:-v\$STAGED_VERSION\}"$/, /^git -C "\$REPO" tag -a "\$tag" /],
  'packaging/upload-release-assets.sh': [/^TAG="\$\{1:\?usage: upload-release-assets\.sh v<TAG> \[--out DIR\]\}"$/, /^gh release upload "\$TAG" /],
};
for (const path of surfaces) {
  const text = readFileSync(join(root, path), 'utf8');
  if (path === 'ops/release.sh' && !text.includes('[ "$expected" != "$tag" ] || { verdict TAG "FAIL reason=tag name must be v-prefixed')) {
    console.log(`FAIL: ${path}: missing tag prefix validation`); failures++;
  }
  const lines = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line || line.startsWith('#')) continue;
    const producer = /^(?:export\s+)?(?:TAG|tag|RELEASE_TAG|GIT_TAG)=|(?:^|[;&|]\s*)git\s+(?:-C\s+"[^"]+"\s+)?tag\s+(?!-l\b|--list\b)|\bgit\s+push\b.*(?:refs\/tags\/|--tags\b)|\bgh\s+release\s+(?:create|upload)\b|^tag_name:|"tag_name"\s*:/.test(line);
    if (producer && !(allowed[path] || []).some(re => re.test(line))) {
      console.log(`FAIL: ${path}:${i + 1}: unreviewed tag-producing expression: ${line}`); failures++;
    }
    if (/packaging\/upload-release-assets\.sh\s+/.test(line) && !line.startsWith('TAG=')) {
      console.log(`FAIL: ${path}:${i + 1}: unreviewed upload script invocation: ${line}`); failures++;
    }
  }
}
// Find invocations in all tracked scripts/workflows, not just the five release surfaces.
const tracked = execFileSync('git', ['ls-files', '-z'], { cwd: root, encoding: 'utf8' }).split('\0').filter(Boolean);
for (const path of tracked.filter(p => /\.(?:sh|ya?ml)$/.test(p) && !surfaces.includes(p))) {
  const lines = readFileSync(join(root, path), 'utf8').split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (!line.startsWith('#') && /(?:^|[\s"'])packaging\/upload-release-assets\.sh\s+/.test(line)) {
      console.log(`FAIL: ${path}:${i + 1}: unreviewed upload script invocation: ${line}`); failures++;
    }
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
