#!/usr/bin/env python3
"""Isolated synthetic Git integration tests for stand-wt.py branch governance (Phase 1 + 2)."""
import datetime as dt
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
TOOL = str(SCRIPTS / 'stand-wt.py')
REQUIRED = ('--owner', 'test-owner', '--session', 'test-session')


def make_runner(case, repo):
    def run(*cmd, cwd=repo, expect=0, env=None):
        merged_env = os.environ.copy()
        if env:
            merged_env.update(env)
        p = subprocess.run(
            cmd,
            cwd=cwd,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            env=merged_env,
        )
        if p.returncode != expect:
            print('$', ' '.join(map(str, cmd)), '\n', p.stdout, sep='')
        case.assertEqual(p.returncode, expect, msg=f'cmd={cmd}\noutput={p.stdout}')
        return p.stdout

    return run


def init_repo(run, repo):
    run('git', 'init', '-q', '-b', 'main', cwd=repo)
    run('git', 'config', 'user.email', 'scratch@example.invalid', cwd=repo)
    run('git', 'config', 'user.name', 'Scratch', cwd=repo)
    (repo / '.gitignore').write_text('/.stand/\n', encoding='utf-8')
    (repo / 'seed.txt').write_text('seed\n', encoding='utf-8')
    run('git', 'add', '.gitignore', 'seed.txt', cwd=repo)
    run('git', 'commit', '-qm', 'init main', cwd=repo)
    run('git', 'checkout', '-q', '-b', 'feat/base', cwd=repo)
    (repo / 'seed.txt').write_text('base\n', encoding='utf-8')
    run('git', 'add', 'seed.txt', cwd=repo)
    run('git', 'commit', '-qm', 'init feat/base', cwd=repo)


class BranchGovernanceTests(unittest.TestCase):
    def test_reconcile_reports_three_way_differences_without_writes(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)
            run('python3', TOOL, '--root', str(repo), 'new', 'registered', '--purpose', 'tracked', '--task', 'task-registered', *REQUIRED)
            run('python3', TOOL, '--root', str(repo), 'new', 'git-only', '--purpose', 'registered before fixture', '--task', 'task-git-only', *REQUIRED)
            registry = repo / '.stand' / 'registry' / 'git-only.json'
            registry.unlink()
            ghost = repo / '.stand' / 'worktrees' / 'directory-only'
            ghost.mkdir()
            before = run('git', 'rev-parse', 'feat/base').strip()
            output = run('python3', TOOL, '--root', str(repo), 'reconcile', '--check', expect=1)
            self.assertIn('[git-only] git-only', output)
            self.assertIn('[directory-only] directory-only', output)
            self.assertIn('owner=unassigned', output)
            self.assertIn('never auto-delete', output)
            self.assertEqual(run('git', 'rev-parse', 'feat/base').strip(), before)
            self.assertTrue(ghost.exists())
            self.assertFalse(registry.exists())

    def test_new_registry_and_10_worktree_cap(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)

            # Missing purpose/ownership/session is rejected before creating a worktree.
            out = run('python3', TOOL, '--root', str(repo), 'new', 'missing-fields', expect=2)
            self.assertIn('--purpose is required', out)
            out = run('python3', TOOL, '--root', str(repo), 'new', 'missing-owners', '--purpose', 'x', expect=2)
            self.assertIn('--task, --owner, and --session are required', out)

            # Create 10 in-use worktrees with required registry metadata.
            for i in range(10):
                wt_name = f'wt-{i:02d}'
                out = run(
                    'python3', TOOL, '--root', str(repo), 'new', wt_name,
                    '--purpose', f'task {i}',
                    '--task', f'task-{1000 + i}',
                    '--owner', 'test-owner', '--session', f'session-{i}',
                    '--ttl-days', '5',
                )
                self.assertIn('Registry:', out.replace('registry ', 'Registry:'))
                reg_file = repo / '.stand' / 'registry' / f'{wt_name}.json'
                self.assertTrue(reg_file.is_file())
                reg = json.loads(reg_file.read_text(encoding='utf-8'))
                self.assertEqual(reg['wt'], wt_name)
                self.assertEqual(reg['branch'], f'feat/{wt_name}')
                self.assertEqual(reg['purpose'], f'task {i}')
                self.assertEqual(reg['task_id'], f'task-{1000 + i}')
                self.assertEqual(reg['owner'], 'test-owner')
                self.assertEqual(reg['session_id'], f'session-{i}')
                self.assertEqual(reg['ttl_days'], 5)
                self.assertEqual(reg['state'], 'active')
                self.assertFalse(reg['pin'])

            # 10th worktree is blocked without an exception and cannot be created implicitly.
            out = run('python3', TOOL, '--root', str(repo), 'new', 'wt-10', '--purpose', 'over cap', '--task', 'task-over', '--owner', 'test-owner', '--session', 'session-over', expect=2)
            self.assertIn('in-use worktree cap reached (10/10)', out)
            self.assertFalse((repo / '.stand' / 'worktrees' / 'wt-10').exists())

            # Emergency requires explicit reason and expiry; record both without auto-pin.
            out = run('python3', TOOL, '--root', str(repo), 'new', 'wt-10', '--purpose', 'emergency override', '--task', 'task-over', '--owner', 'test-owner', '--session', 'session-over', '--emergency', expect=2)
            self.assertIn('--emergency requires --emergency-reason and --emergency-until', out)
            future = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)).isoformat()
            out = run('python3', TOOL, '--root', str(repo), 'new', 'wt-10', '--purpose', 'emergency override', '--task', 'task-over', '--owner', 'test-owner', '--session', 'session-over', '--emergency', '--emergency-reason', 'capacity spike', '--emergency-until', future)
            self.assertIn('WARNING: bypassing in-use worktree cap (10/10)', out)
            reg10 = json.loads((repo / '.stand' / 'registry' / 'wt-10.json').read_text(encoding='utf-8'))
            self.assertFalse(reg10['pin'])
            self.assertEqual(reg10['emergency_reason'], 'capacity spike')
            self.assertEqual(reg10['session_id'], 'session-over')

    def test_orphan_claim_and_dirty_archive_are_non_destructive(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)
            run('python3', TOOL, '--root', str(repo), 'new', 'orphan-test', '--purpose', 'orphan fixture', '--task', 'task-orphan', '--owner', 'old-owner', '--session', 'old-session')
            wt = repo / '.stand' / 'worktrees' / 'orphan-test'
            (wt / 'wip.txt').write_text('uncommitted data\n', encoding='utf-8')
            reg_path = repo / '.stand' / 'registry' / 'orphan-test.json'
            reg = json.loads(reg_path.read_text(encoding='utf-8'))
            reg['last_heartbeat_at'] = '2020-01-01T00:00:00+00:00'
            reg_path.write_text(json.dumps(reg), encoding='utf-8')
            out = run('python3', TOOL, '--root', str(repo), 'orphan', '--grace-hours', '2', expect=1)
            self.assertIn('ORPHAN-CANDIDATE orphan-test', out)
            claim = run('python3', TOOL, '--root', str(repo), 'claim', 'orphan-test', '--owner', 'new-owner', '--session', 'new-session')
            self.assertIn('CLAIMED orphan-test', claim)
            out = run('python3', TOOL, '--root', str(repo), 'orphan', '--grace-hours', '2')
            self.assertNotIn('ORPHAN-CANDIDATE orphan-test', out)
            archived = run('python3', TOOL, '--root', str(repo), 'archive-dirty', 'orphan-test')
            self.assertIn('retain_days=30', archived)
            self.assertTrue(wt.exists())
            self.assertTrue((wt / 'wip.txt').exists())
            archive = next((repo / '.stand' / 'archive' / 'orphan').glob('*.tar.gz'))
            self.assertTrue(archive.is_file())

    def test_pin_request_pending_is_not_approval(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)
            run('python3', TOOL, '--root', str(repo), 'new', 'retain', '--purpose', 'keep for review', '--task', 'task-retain', '--owner', 'owner', '--session', 'session-retain')
            out = run('python3', TOOL, '--root', str(repo), 'pin-request', 'retain', '--reason', 'review needed', '--until', (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=3)).isoformat(), '--applicant', 'owner')
            self.assertIn('approval=pending', out)
            reg = json.loads((repo / '.stand' / 'registry' / 'retain.json').read_text(encoding='utf-8'))
            self.assertEqual(reg['retain_request']['approval'], 'pending')
            self.assertFalse(reg['pin'])
            out = run('python3', TOOL, '--root', str(repo), 'new', 'self-pin', '--purpose', 'cannot self approve', '--task', 'task-self-pin', '--owner', 'owner', '--session', 'session-self-pin', '--pin', '--pin-reason', 'self approval', expect=2)
            self.assertIn('--pin is not self-approval', out)

    def test_status_detects_stale_drifted_merged_and_detached(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)

            # 1. Merged hanging worktree
            run('python3', TOOL, '--root', str(repo), 'new', 'merged-wt', '--purpose', 'already merged', '--task', 'task-merged', *REQUIRED)
            # 2. Stale + drifted worktree (old commit > 7 days ago, and feat/base advances > 30 commits)
            run('python3', TOOL, '--root', str(repo), 'new', 'stale-wt', '--purpose', 'old work', '--task', 'task-stale', *REQUIRED)
            stale_path = repo / '.stand' / 'worktrees' / 'stale-wt'
            (stale_path / 'old.txt').write_text('old\n', encoding='utf-8')
            run('git', 'add', 'old.txt', cwd=stale_path)
            old_env = {'GIT_AUTHOR_DATE': '2020-01-01T00:00:00Z', 'GIT_COMMITTER_DATE': '2020-01-01T00:00:00Z'}
            run('git', 'commit', '-qm', 'very old commit', cwd=stale_path, env=old_env)

            # 3. Detached orphan worktree
            detached_path = repo / '.stand' / 'worktrees' / 'ghost-wt'
            run('git', 'worktree', 'add', '--detach', str(detached_path), 'feat/base', cwd=repo)

            # Advance feat/base by 32 commits so stale-wt is drifted (>30 commits behind).
            for i in range(32):
                (repo / 'advance.txt').write_text(f'{i}\n', encoding='utf-8')
                run('git', 'add', 'advance.txt', cwd=repo)
                run('git', 'commit', '-qm', f'advance {i}', cwd=repo)

            out = run('python3', TOOL, '--root', str(repo), 'status', '--json')
            data = json.loads(out)
            summary = data['summary']
            self.assertEqual(summary['in_use_worktrees'], 3)
            self.assertEqual(summary['merged_hanging'], 1)
            self.assertEqual(summary['detached_orphan'], 1)
            self.assertEqual(summary['stale'], 1)
            self.assertEqual(summary['drifted'], 1)

            by_wt = {w['wt']: w for w in data['worktrees']}
            self.assertIn('merged_hanging', by_wt['merged-wt']['flags'])
            self.assertIn('stale', by_wt['stale-wt']['flags'])
            self.assertIn('drifted', by_wt['stale-wt']['flags'])
            self.assertIn('detached_orphan', by_wt['ghost-wt']['flags'])

    def test_gc_dry_run_apply_dirty_pin_and_detached_protection(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)

            # Clean merged worktree -> should be removed by gc --apply
            run('python3', TOOL, '--root', str(repo), 'new', 'clean-merged', '--purpose', 'clean merged', '--task', 'task-clean-merged', *REQUIRED)
            # Dirty merged worktree -> must be skipped
            run('python3', TOOL, '--root', str(repo), 'new', 'dirty-merged', '--purpose', 'dirty merged', '--task', 'task-dirty-merged', *REQUIRED)
            (repo / '.stand' / 'worktrees' / 'dirty-merged' / 'wip.txt').write_text('wip\n', encoding='utf-8')
            # Previously pinned hint is not an approval and must not prevent cleanup.
            run('python3', TOOL, '--root', str(repo), 'new', 'pinned-merged', '--purpose', 'demo', '--task', 'task-pinned', *REQUIRED)
            run('python3', TOOL, '--root', str(repo), 'pin-request', 'pinned-merged', '--reason', 'keep demo', '--until', (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)).isoformat(), '--applicant', 'test-owner')
            reg_path = repo / '.stand' / 'registry' / 'pinned-merged.json'
            reg = json.loads(reg_path.read_text(encoding='utf-8'))
            reg['retain_request']['approval'] = 'approved'
            reg['retain_request']['until'] = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)).isoformat()
            reg_path.write_text(json.dumps(reg), encoding='utf-8')
            # Unmerged clean worktree -> must not be touched
            run('python3', TOOL, '--root', str(repo), 'new', 'active-wt', '--purpose', 'in flight', '--task', 'task-active', *REQUIRED)
            active_path = repo / '.stand' / 'worktrees' / 'active-wt'
            (active_path / 'feat.txt').write_text('wip\n', encoding='utf-8')
            run('git', 'add', 'feat.txt', cwd=active_path)
            run('git', 'commit', '-qm', 'unmerged commit', cwd=active_path)
            # Clean detached + dirty detached
            clean_ghost = repo / '.stand' / 'worktrees' / 'clean-ghost'
            dirty_ghost = repo / '.stand' / 'worktrees' / 'dirty-ghost'
            run('git', 'worktree', 'add', '--detach', str(clean_ghost), 'feat/base', cwd=repo)
            run('git', 'worktree', 'add', '--detach', str(dirty_ghost), 'feat/base', cwd=repo)
            (dirty_ghost / 'untracked.txt').write_text('x\n', encoding='utf-8')

            # Dry-run mutates nothing.
            dry_out = run('python3', TOOL, '--root', str(repo), 'gc', '--include-detached')
            self.assertIn('DRY-RUN merged worktree clean-merged', dry_out)
            self.assertIn('DRY-RUN detached worktree clean-ghost', dry_out)
            self.assertIn('SKIP worktree+branch dirty-merged (feat/dirty-merged): dirty=True', dry_out)
            self.assertIn('SKIP worktree+branch pinned-merged (feat/pinned-merged): pinned (keep demo)', dry_out)
            self.assertIn('SKIP worktree dirty-ghost: dirty=True', dry_out)
            self.assertTrue((repo / '.stand' / 'worktrees' / 'clean-merged').exists())
            self.assertTrue(clean_ghost.exists())

            # Apply removes only clean-merged + feat/clean-merged + clean-ghost.
            apply_out = run('python3', TOOL, '--root', str(repo), 'gc', '--apply', '--include-detached')
            self.assertIn('DELETE merged worktree clean-merged', apply_out)
            self.assertIn('DELETE detached worktree clean-ghost', apply_out)
            self.assertFalse((repo / '.stand' / 'worktrees' / 'clean-merged').exists())
            self.assertFalse(clean_ghost.exists())
            run('git', 'show-ref', '--verify', '--quiet', 'refs/heads/feat/clean-merged', expect=1)

            # Protected trees/branches remain intact.
            self.assertTrue((repo / '.stand' / 'worktrees' / 'dirty-merged').exists())
            self.assertTrue((repo / '.stand' / 'worktrees' / 'pinned-merged').exists())
            self.assertTrue((repo / '.stand' / 'worktrees' / 'active-wt').exists())
            self.assertTrue(dirty_ghost.exists())
            reg = json.loads((repo / '.stand' / 'registry' / 'clean-merged.json').read_text(encoding='utf-8'))
            self.assertEqual(reg['state'], 'merged')

    def test_land_never_checks_out_primary_target_branch(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)
            run('git', 'checkout', '-q', 'main')
            primary_branch = run('git', 'branch', '--show-current').strip()
            run('python3', TOOL, '--root', str(repo), 'new', 'land-main', '--purpose', 'isolated target test', '--task', 'task-land', *REQUIRED)
            wt = repo / '.stand' / 'worktrees' / 'land-main'
            (wt / 'landed.txt').write_text('landed\n', encoding='utf-8')
            run('git', 'add', 'landed.txt', cwd=wt)
            run('git', 'commit', '-qm', 'landed feature', cwd=wt)
            run('python3', TOOL, '--root', str(repo), 'land', 'land-main')
            self.assertEqual(run('git', 'branch', '--show-current', cwd=repo).strip(), primary_branch)
            self.assertEqual(run('git', 'show', 'feat/base:landed.txt').strip(), 'landed')
            self.assertFalse((repo / 'landed.txt').exists())

    def test_land_cycle_gate_and_pin_protection(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)

            # 1. Normal feature worktree: dry-run, failing gate, then passing gate.
            # Keep primary checked out at its baseline (e.g. dev/main or feat/base); land must never switch it or run merge there.
            primary_branch = run('git', 'branch', '--show-current').strip()
            main_worktree_path = run('git', 'worktree', 'list', '--porcelain').splitlines()[0][9:]
            run('python3', TOOL, '--root', str(repo), 'new', 'feat-a', '--purpose', 'deliver feature A', '--task', 'task-1', *REQUIRED)
            wt_a = repo / '.stand' / 'worktrees' / 'feat-a'
            (wt_a / 'a.txt').write_text('feature A\n', encoding='utf-8')
            run('git', 'add', 'a.txt', cwd=wt_a)
            run('git', 'commit', '-qm', 'add feature A', cwd=wt_a)

            dry = run('python3', TOOL, '--root', str(repo), 'land', 'feat-a', '--dry-run')
            self.assertIn('DRY-RUN land feat-a: feat/feat-a -> feat/base (--no-ff)', dry)
            self.assertTrue(wt_a.exists())

            # Failing gate retains worktree and branch.
            fail_out = run('python3', TOOL, '--root', str(repo), 'land', 'feat-a', '--gate-cmd', 'python3 -c "import sys; sys.exit(1)"', expect=2)
            self.assertIn('merge gate failed', fail_out)
            self.assertTrue(wt_a.exists())
            self.assertEqual(run('git', 'branch', '--show-current', cwd=main_worktree_path).strip(), primary_branch)
            # Negative control: production invocation points at branch checkout/merge in primary;
            # this guard intentionally goes red if either behavior returns.
            land_source = Path(TOOL).read_text(encoding='utf-8')
            self.assertNotIn("['git', 'checkout', target_branch]", land_source)
            self.assertIn("['git', 'merge', '--no-ff', '--no-edit', branch]", land_source)
            self.assertIn("cwd=merge_wt,", land_source)
            self.assertNotIn("['git', 'merge', '--no-ff', '--no-edit', branch],\n        cwd=project", land_source)

            # Passing gate on a fresh feature worktree cleans up worktree + branch and updates registry.
            run('python3', TOOL, '--root', str(repo), 'new', 'feat-b', '--purpose', 'deliver feature B', '--task', 'task-2', *REQUIRED)
            wt_b = repo / '.stand' / 'worktrees' / 'feat-b'
            (wt_b / 'b.txt').write_text('feature B\n', encoding='utf-8')
            run('git', 'add', 'b.txt', cwd=wt_b)
            run('git', 'commit', '-qm', 'add feature B', cwd=wt_b)

            land_out = run('python3', TOOL, '--root', str(repo), 'land', 'feat-b', '--gate-cmd', 'python3 -c "import sys; sys.exit(0)"')
            self.assertIn('LANDED feat-b (feat/feat-b -> feat/base); removed worktree', land_out)
            self.assertEqual(run('git', 'branch', '--show-current', cwd=main_worktree_path).strip(), primary_branch)
            self.assertFalse(wt_b.exists())
            self.assertEqual(run('git', 'show-ref', '--verify', '--quiet', 'refs/heads/feat/feat-b', expect=0), '')
            reg_b = json.loads((repo / '.stand' / 'registry' / 'feat-b.json').read_text(encoding='utf-8'))
            self.assertEqual(reg_b['state'], 'merged')
            self.assertEqual(reg_b['merge_target'], 'feat/base')
            self.assertEqual(reg_b['merge_commit'], run('git', 'rev-parse', 'feat/base').strip())
            self.assertEqual(run('git', 'show', 'feat/base:b.txt').strip(), 'feature B')
            self.assertFalse((repo / 'b.txt').exists())

            # 2. Pinned worktree merges into feat/base but keeps worktree & branch.
            run('python3', TOOL, '--root', str(repo), 'new', 'demo-c', '--purpose', 'demo C', '--task', 'task-demo', *REQUIRED)
            run('python3', TOOL, '--root', str(repo), 'pin-request', 'demo-c', '--reason', 'demo retention', '--until', (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)).isoformat(), '--applicant', 'test-owner')
            demo_reg_path = repo / '.stand' / 'registry' / 'demo-c.json'
            demo_reg = json.loads(demo_reg_path.read_text(encoding='utf-8'))
            demo_reg['retain_request']['approval'] = 'approved'
            demo_reg['retain_request']['until'] = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)).isoformat()
            demo_reg_path.write_text(json.dumps(demo_reg), encoding='utf-8')
            wt_c = repo / '.stand' / 'worktrees' / 'demo-c'
            (wt_c / 'c.txt').write_text('demo C\n', encoding='utf-8')
            run('git', 'add', 'c.txt', cwd=wt_c)
            run('git', 'commit', '-qm', 'add demo C', cwd=wt_c)

            pin_out = run('python3', TOOL, '--root', str(repo), 'land', 'demo-c')
            self.assertIn('kept worktree and branch (pinned: demo retention)', pin_out)
            self.assertTrue(wt_c.exists())
            run('git', 'show-ref', '--verify', '--quiet', 'refs/heads/feat/demo-c')
            reg_c = json.loads((repo / '.stand' / 'registry' / 'demo-c.json').read_text(encoding='utf-8'))
            self.assertEqual(reg_c['state'], 'merged')

    def test_gc_ttl_expired_unmerged_demotes_to_branch_only_and_protects_dirty(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            run = make_runner(self, repo)
            init_repo(run, repo)

            old_env = {'GIT_AUTHOR_DATE': '2020-01-01T00:00:00Z', 'GIT_COMMITTER_DATE': '2020-01-01T00:00:00Z'}

            # 1. Clean unmerged worktree past 7-day TTL -> gc --apply removes WT, keeps branch, sets state=branch_only
            run('python3', TOOL, '--root', str(repo), 'new', 'ttl-clean', '--purpose', 'stale feature', '--task', 'task-ttl-1', *REQUIRED)
            wt_clean = repo / '.stand' / 'worktrees' / 'ttl-clean'
            (wt_clean / 'work.txt').write_text('unmerged work\n', encoding='utf-8')
            run('git', 'add', 'work.txt', cwd=wt_clean)
            run('git', 'commit', '-qm', 'old unmerged commit', cwd=wt_clean, env=old_env)

            # 2. Dirty unmerged worktree past 7-day TTL -> must be skipped to protect WIP
            run('python3', TOOL, '--root', str(repo), 'new', 'ttl-dirty', '--purpose', 'dirty stale feature', '--task', 'task-ttl-2', *REQUIRED)
            wt_dirty = repo / '.stand' / 'worktrees' / 'ttl-dirty'
            (wt_dirty / 'dirty.txt').write_text('old commit\n', encoding='utf-8')
            run('git', 'add', 'dirty.txt', cwd=wt_dirty)
            run('git', 'commit', '-qm', 'old commit', cwd=wt_dirty, env=old_env)
            (wt_dirty / 'wip.txt').write_text('uncommitted wip\n', encoding='utf-8')

            # 3. Pinned unmerged worktree past 7-day TTL -> must be skipped
            run('python3', TOOL, '--root', str(repo), 'new', 'ttl-pinned', '--purpose', 'pinned stale', '--task', 'task-ttl-3', *REQUIRED)
            run('python3', TOOL, '--root', str(repo), 'pin-request', 'ttl-pinned', '--reason', 'keep wt', '--until', (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)).isoformat(), '--applicant', 'test-owner')
            pinned_reg_path = repo / '.stand' / 'registry' / 'ttl-pinned.json'
            pinned_reg = json.loads(pinned_reg_path.read_text(encoding='utf-8'))
            pinned_reg['retain_request']['approval'] = 'approved'
            pinned_reg['retain_request']['until'] = (dt.datetime.now(dt.timezone.utc) + dt.timedelta(days=1)).isoformat()
            pinned_reg_path.write_text(json.dumps(pinned_reg), encoding='utf-8')
            wt_pinned = repo / '.stand' / 'worktrees' / 'ttl-pinned'
            (wt_pinned / 'pin.txt').write_text('pinned\n', encoding='utf-8')
            run('git', 'add', 'pin.txt', cwd=wt_pinned)
            run('git', 'commit', '-qm', 'old pinned commit', cwd=wt_pinned, env=old_env)

            # Dry-run previews ttl-clean without removing it.
            dry_out = run('python3', TOOL, '--root', str(repo), 'gc')
            self.assertIn('DRY-RUN ttl-expired worktree ttl-clean', dry_out)
            self.assertIn('keeping branch feat/ttl-clean (branch_only)', dry_out)
            self.assertIn('SKIP worktree (ttl) ttl-dirty (feat/ttl-dirty): dirty=True', dry_out)
            self.assertIn('SKIP worktree (ttl) ttl-pinned (feat/ttl-pinned): pinned (keep wt)', dry_out)
            self.assertTrue(wt_clean.exists())

            # Before apply: 3 in-use worktrees
            status_before = json.loads(run('python3', TOOL, '--root', str(repo), 'status', '--json'))
            self.assertEqual(status_before['summary']['in_use_worktrees'], 3)

            # Apply: removes ttl-clean WT only, keeps feat/ttl-clean branch, updates registry to branch_only
            apply_out = run('python3', TOOL, '--root', str(repo), 'gc', '--apply')
            self.assertIn('DELETE ttl-expired worktree ttl-clean', apply_out)
            self.assertIn('keeping branch feat/ttl-clean (branch_only)', apply_out)
            self.assertIn('removed_worktrees=1 removed_branches=0', apply_out)
            self.assertFalse(wt_clean.exists())
            run('git', 'show-ref', '--verify', '--quiet', 'refs/heads/feat/ttl-clean')

            reg_clean = json.loads((repo / '.stand' / 'registry' / 'ttl-clean.json').read_text(encoding='utf-8'))
            self.assertEqual(reg_clean['state'], 'branch_only')
            self.assertEqual(reg_clean['purpose'], 'stale feature')
            self.assertEqual(reg_clean['task_id'], 'task-ttl-1')
            self.assertIn('demoted_at', reg_clean)

            # Dirty and pinned worktrees remain intact.
            self.assertTrue(wt_dirty.exists())
            self.assertTrue(wt_pinned.exists())

            # After apply: in_use_worktrees drops to 2, and feat/ttl-clean appears in unlinked_branches with state=branch_only
            status_after = json.loads(run('python3', TOOL, '--root', str(repo), 'status', '--json'))
            self.assertEqual(status_after['summary']['in_use_worktrees'], 2)
            unlinked = {b['branch']: b for b in status_after['unlinked_branches']}
            self.assertIn('feat/ttl-clean', unlinked)
            self.assertEqual(unlinked['feat/ttl-clean']['state'], 'branch_only')
            self.assertEqual(unlinked['feat/ttl-clean']['purpose'], 'stale feature')


if __name__ == '__main__':
    unittest.main()
