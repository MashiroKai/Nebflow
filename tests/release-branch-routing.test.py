#!/usr/bin/env python3
"""Static release routing contract; requires PyYAML, does not execute CI.

Scenarios: release routing and channel pointers; no main writeback.
"""
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

import yaml

root = Path(__file__).resolve().parents[1]
ci_text = (root / '.gitlab-ci.yml').read_text()
ci = yaml.safe_load(ci_text)
full_rule = ci['.rules-full']['rules'][1]['if']
release_rule = ci['release']['rules'][0]['if']


def matches(rule, branch):
    pattern = re.search(r'=~ /(.*)/$', rule).group(1).replace(r'\/', '/')
    return bool(re.fullmatch(pattern, branch))


for branch, full, release in [
    ('main', True, False), ('feat/base', True, False),
    ('release/beta', True, True),
    ('release/stable', True, True), ('beta', False, False),
    ('release', False, False), ('release/other', False, False),
    ('feature/release/beta', False, False), ('feat/other', False, False),
]:
    assert matches(full_rule, branch) == full, branch
    assert matches(release_rule, branch) == release, branch

script = '\n'.join(ci['release']['script'])
assert '"$CI_COMMIT_BRANCH" = "release/beta"' in script
assert 'release/beta)   POINTER="latest-beta-version.txt"' in script
assert 'release/stable) POINTER="latest-version.txt"' in script
assert '/repository/commits' not in script
assert 'export TAG="v${VERSION}"' in script
assert 'refs/tags/$TAG' in script
assert 'git tag "$TAG"' in script
assert '"tag_name": os.environ["TAG"]' in script
assert 'printf \'%s\' "$VERSION" > /tmp/pointer.txt' in script

# Exercise the actual GitLab PREV selection with mixed legacy and prefixed refs.
prev_block = next(s for s in ci['release']['script'] if 'PREV=$(git ls-remote' in s)
prev_expr = prev_block.split('      if [ -n "$PREV" ];')[0] if '      if [ -n "$PREV" ];' in prev_block else prev_block.split('if [ -n "$PREV" ];')[0]
def previous(refs):
    shell = 'git() { printf "%s" "$REFS"; }\n' + prev_expr + '\nprintf "%s" "$PREV"'
    import os
    return subprocess.run([shutil.which('bash') or 'bash', '-c', shell], env={**os.environ, 'REFS': refs, 'CI_REPOSITORY_URL': 'unused'}, capture_output=True, text=True, check=True).stdout
assert previous('a\trefs/tags/v2026.11.9-beta.1\nb\trefs/tags/2026.11.26-beta.1\n') == '2026.11.26-beta.1', 'latest normalized version must win'
assert previous('a\trefs/tags/v2026.11.26-beta.1\na\trefs/tags/v2026.11.26-beta.1^{}\nb\trefs/tags/fullgate-9999\n') == 'v2026.11.26-beta.1', 'ignore peeled and non-release refs'
assert previous('a\trefs/tags/v2026.11.26\nb\trefs/tags/v2026.11.26-beta.1\n') == 'v2026.11.26', 'stable follows prerelease'
assert previous('a\trefs/tags/v2026.11.26-alpha.9\nb\trefs/tags/2026.11.26-beta.11\nc\trefs/tags/v2026.11.26-beta.2\nd\trefs/tags/v2026.11.26-rc.1\n') == 'v2026.11.26-rc.1', 'prerelease identifiers follow semver'
assert previous('a\trefs/tags/v2026.11.26-beta.11\nb\trefs/tags/v2026.11.26-beta.2\n') == 'v2026.11.26-beta.11', 'numeric prerelease identifiers compare numerically'
assert previous('a\trefs/tags/v2026.11.26.2\nb\trefs/tags/v2026.11.26.10-beta.1-dev.a1\n') == 'v2026.11.26.10-beta.1-dev.a1', 'four-part release version must be recognized'
assert previous('') == '', 'no tags must select initial release'

# Branch-governance batch (2026-11-17): MR checks must take source AND target and
# fail closed when either side is missing; development branches never merge
# straight into main; feat/base pipelines run the full job set.
static_script = '\n'.join(ci['static']['script'])
assert 'tools/stand-branch-guard --check-mr' in static_script
assert '${CI_MERGE_REQUEST_SOURCE_BRANCH_NAME:?Missing MR source branch}' in static_script
assert '${CI_MERGE_REQUEST_TARGET_BRANCH_NAME:?Missing MR target branch}' in static_script
assert '--check-pr-source' not in static_script

# BaseLoader retains the GitHub Actions 'on' key as a string.
for name, branch in [('release.yml', 'release/beta'), ('auto-release.yml', 'release/stable')]:
    path = root / '.github/workflows' / name
    text = path.read_text()
    workflow = yaml.load(text, Loader=yaml.BaseLoader)
    assert workflow['on']['push']['branches'] == [branch]
    assert 'git push origin "refs/tags/' in text
    assert 'Sync version to main' not in text
    assert 'contents/VERSION?ref=main' not in text
# Exercise the gate on an isolated fixture, including the missing-prefix negative.
with tempfile.TemporaryDirectory() as tmp:
    fixture = Path(tmp)
    for rel in ['scripts/check-tag-format.mjs', '.github/workflows/release.yml',
                '.github/workflows/auto-release.yml', '.gitlab-ci.yml', 'ops/release.sh',
                'packaging/upload-release-assets.sh', 'release/install.sh', 'release/install.ps1']:
        dest = fixture / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text((root / rel).read_text())
    workflows = [fixture / '.github/workflows' / n for n in ('release.yml', 'auto-release.yml')]
    for workflow in workflows:
        text = workflow.read_text()
        text = text.replace('^${{ steps.version.outputs.version }}$', '^v${{ steps.version.outputs.version }}$')
        text = text.replace('git tag "${{ needs.build-jar.outputs.version }}"', 'git tag "v${{ needs.build-jar.outputs.version }}"')
        text = text.replace('tag_name: "${{ needs.build-jar.outputs.version }}"', 'tag_name: "v${{ needs.build-jar.outputs.version }}"')
        workflow.write_text(text)
    subprocess.run(['git', 'init', '-q', str(fixture)], check=True)
    subprocess.run(['git', '-C', str(fixture), 'add', '.'], check=True)
    def gate():
        return subprocess.run(['node', str(fixture / 'scripts/check-tag-format.mjs')], capture_output=True, text=True)
    result = gate()
    assert result.returncode == 0, 'v-prefixed workflows must pass gate: ' + result.stdout
    for rel, bad in [
        ('.github/workflows/release.yml', 'git tag "$VERSION"'),
        ('.gitlab-ci.yml', 'git tag "$VERSION"'),
        ('ops/release.sh', 'git tag "$VERSION"'),
    ]:
        target = fixture / rel
        original = target.read_text()
        target.write_text(original + '\n' + bad + '\n')
        assert gate().returncode != 0, f'missing v must fail gate: {rel}'
        target.write_text(original)
    ops = fixture / 'ops/release.sh'
    original = ops.read_text()
    ops.write_text(original.replace('[ "$expected" != "$tag" ]', '[ "$expected" = "$tag" ]'))
    assert gate().returncode != 0, 'ops prefix validation must be enforced'
    ops.write_text(original)
    workflow = workflows[0]
    original = workflow.read_text()
    workflow.write_text(original + '\npackaging/upload-release-assets.sh "$VERSION"\n')
    assert gate().returncode != 0, 'bare upload call must fail gate'
    workflow.write_text(original)

print('PASS: release routing, channel pointers, tags, no main writeback, MR direction fail-closed')
