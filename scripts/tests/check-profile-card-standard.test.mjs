import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { runProfileCardStandardAudit } from '../check-profile-card-standard.mjs';

const REPO_ROOT = path.resolve(import.meta.dirname, '..', '..');

test('check-profile-card-standard passes on current repository', () => {
  const res = runProfileCardStandardAudit(REPO_ROOT);
  assert.equal(res.ok, true, `Expected 0 errors, got:\n${res.errors.join('\n')}`);
});

test('check-profile-card-standard catches unregistered profile card & forbidden legacy patterns', () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'pcs-test-'));
  try {
    fs.mkdirSync(path.join(tmp, 'design-language', 'references', 'frontend'), { recursive: true });
    fs.mkdirSync(path.join(tmp, 'src', 'main', 'resources', 'web', 'js', 'components'), { recursive: true });
    fs.mkdirSync(path.join(tmp, 'src', 'main', 'resources', 'web', 'css'), { recursive: true });

    fs.copyFileSync(
      path.join(REPO_ROOT, 'design-language', 'references', 'frontend', 'profile-card-standard.md'),
      path.join(tmp, 'design-language', 'references', 'frontend', 'profile-card-standard.md')
    );
    fs.copyFileSync(
      path.join(REPO_ROOT, 'src', 'main', 'resources', 'web', 'js', 'components', 'profileCardKit.js'),
      path.join(tmp, 'src', 'main', 'resources', 'web', 'js', 'components', 'profileCardKit.js')
    );
    fs.copyFileSync(
      path.join(REPO_ROOT, 'src', 'main', 'resources', 'web', 'css', 'settingsRows.css'),
      path.join(tmp, 'src', 'main', 'resources', 'web', 'css', 'settingsRows.css')
    );
    fs.copyFileSync(
      path.join(REPO_ROOT, 'src', 'main', 'resources', 'web', 'js', 'botMode.js'),
      path.join(tmp, 'src', 'main', 'resources', 'web', 'js', 'botMode.js')
    );
    fs.writeFileSync(
      path.join(tmp, 'src', 'main', 'resources', 'web', 'js', 'profileFace.js'),
      'export function openFriendProfile() { const x = "profile-hero-dot"; }\n',
      'utf8'
    );
    fs.writeFileSync(
      path.join(tmp, 'src', 'main', 'resources', 'web', 'js', 'rogueCard.js'),
      'el.dataset.profileCard = "rogue-unregistered-card";\n',
      'utf8'
    );

    const res = runProfileCardStandardAudit(tmp);
    assert.equal(res.ok, false);
    assert.ok(res.errors.some((e) => e.includes('profile-hero-dot')));
    assert.ok(res.errors.some((e) => e.includes('rogue-unregistered-card')));
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
