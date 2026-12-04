#!/usr/bin/env python3
"""Manage project worktrees and audit temporary delivery artifacts.

`new` has two backends (`--backend native|cow`, default `native` = the historic
behaviour). `cow` delegates population to `scripts/stand-wt-cow.py` (APFS clonefile
seeding) and falls back to native with an explicit reason whenever equivalence cannot be
proven; everything else in this file — branch baseline, merge-base verification, paths,
temporary delivery dirs, the manifest contract — is unchanged and backend-independent.
"""
import argparse
import datetime as dt
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import sys
import tempfile
import time


SCRIPTS_DIR = Path(__file__).resolve().parent

# Temporary artifacts carry a seven-day TTL (author ruling 2026-11-16). One named
# constant, shared by the routine audit red and the cleaner's default window.
TTL_DAYS = 7

MAX_IN_USE_WORKTREES = 10
DEFAULT_STALE_DAYS = 7
DEFAULT_DRIFT_COMMITS = 30
FIXED_BRANCHES = frozenset({'main', 'feat/base', 'develop'})
VALID_REGISTRY_STATES = frozenset({
    'active',
    'ready_to_merge',
    'ready-to-merge',
    'merged',
    'merged_pending_clean',
    'branch_only',
    'stale',
    'abandoned',
})


def is_fixed_branch(branch):
    if not branch:
        return False
    return branch in FIXED_BRANCHES or branch.startswith('release/')


def registry_dir(project):
    return project / '.stand' / 'registry'


def registry_path(project, wt):
    return registry_dir(project) / f'{name(wt)}.json'


def write_registry(project, wt, data):
    rdir = registry_dir(project)
    rdir.mkdir(parents=True, exist_ok=True)
    target = registry_path(project, wt)
    tmp_file = rdir / f'.{name(wt)}.json.tmp.{os.getpid()}'
    tmp_file.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    os.replace(tmp_file, target)
    return target


def read_registry(project, wt):
    try:
        path = registry_path(project, wt)
    except ValueError:
        return None
    if not path.is_file() or path.is_symlink():
        return None
    try:
        data = json.loads(path.read_text(encoding='utf-8'))
        return data if isinstance(data, dict) else None
    except (OSError, ValueError):
        return None


def load_all_registries(project):
    rdir = registry_dir(project)
    result = {}
    if not rdir.is_dir() or rdir.is_symlink():
        return result
    for p in sorted(rdir.glob('*.json')):
        if p.is_symlink() or not p.is_file():
            continue
        try:
            data = json.loads(p.read_text(encoding='utf-8'))
            if isinstance(data, dict):
                result[p.stem] = data
        except (OSError, ValueError):
            continue
    return result


def cow_backend():
    """Load `scripts/stand-wt-cow.py` (dash in the name ⇒ not importable by module path)."""
    if not hasattr(cow_backend, 'module'):
        path = Path(__file__).resolve().parent / 'stand-wt-cow.py'
        spec = importlib.util.spec_from_file_location('stand_wt_cow', path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        cow_backend.module = module
    return cow_backend.module


def git(*args, cwd=None):
    return subprocess.check_output(['git', *map(str, args)], cwd=cwd, stderr=subprocess.PIPE).decode().strip()


def root():
    # The first entry is the main checkout, including when invoked from a linked worktree.
    return Path(git('worktree', 'list', '--porcelain').splitlines()[0][9:])


def name(value):
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]*', value) or value in ('.', '..', 'worktree-audit'):
        raise ValueError('invalid worktree name')
    return value


def digest(data):
    return hashlib.sha256(data).hexdigest()


def inventory(directory):
    result = []
    for p in sorted(directory.rglob('*')):
        if p.is_symlink():
            raise ValueError(f'symlink forbidden: {p}')
        if p.is_file() and p != directory / 'MANIFEST.md':
            result.append(p)
    return result


def audit(project, wt, ttl_days=TTL_DAYS):
    directory = project / '.stand' / 'tmp' / name(wt)
    if directory.is_symlink() or (directory / 'MANIFEST.md').is_symlink() or not directory.is_dir():
        raise ValueError(f'not a safe tmp directory: {directory}')
    # Use the named worktree's committed HEAD, not the main checkout's branch.
    checkout = project / '.stand' / 'worktrees' / wt
    checkout = checkout if (checkout / '.git').is_file() else project
    lines = ['# Artifact manifest', '', '| Relative path | Bytes | mtime | Status |', '| --- | ---: | --- | --- |']
    counts = [0, 0]
    expired = []
    now = time.time()
    for path in inventory(directory):
        rel = path.relative_to(directory).as_posix()
        if '|' in rel or '\n' in rel or '\r' in rel:
            raise ValueError(f'unsupported filename: {rel!r}')
        status = '未入库'
        if rel.startswith('delivery/') and rel.count('/') >= 2:
            target = rel
            try:
                committed = subprocess.check_output(['git', 'show', f'HEAD:{target}'], cwd=checkout, stderr=subprocess.DEVNULL)
                if digest(path.read_bytes()) == digest(committed):
                    commit = git('log', '-1', '--format=%H', 'HEAD', '--', target, cwd=checkout)
                    stamp = git('show', '-s', '--format=%ci', commit, cwd=checkout)[:16]
                    status = f'入库 {stamp} {commit}'
            except subprocess.CalledProcessError:
                pass
        counts[status != '未入库'] += 1
        stat = path.stat()
        mtime = dt.datetime.fromtimestamp(stat.st_mtime).isoformat(timespec='seconds')
        # The routine red: an uncommitted artifact past the TTL is a delivery
        # defect, not merely old scratch (author ruling 2026-11-16).
        if status == '未入库' and now - stat.st_mtime > ttl_days * 86400:
            expired.append((rel, mtime))
        lines.append(f'| {rel} | {stat.st_size} | {mtime} | {status} |')
    (directory / 'MANIFEST.md').write_text('\n'.join(lines) + '\n', encoding='utf-8')
    for rel, mtime in expired:
        print(f'RED {directory.name}: uncommitted and past the {ttl_days}-day TTL ({mtime}): {rel}')
    if expired:
        print(f'RED {directory.name}: {len(expired)} uncommitted file(s) past the {ttl_days}-day TTL')
    return counts


def list_worktrees(project):
    raw = git('worktree', 'list', '--porcelain', cwd=project)
    entries = []
    for idx, record in enumerate(raw.split('\n\n')):
        if not record.strip():
            continue
        fields = record.splitlines()
        path = Path(fields[0][9:])
        wt = path.name
        branch = next((x[7:].removeprefix('refs/heads/') for x in fields if x.startswith('branch ')), None)
        head = next((x[5:] for x in fields if x.startswith('HEAD ')), '?')
        detached = any(x == 'detached' for x in fields) or branch is None
        locked = any(x == 'locked' or x.startswith('locked ') for x in fields)
        prunable = any(x == 'prunable' or x.startswith('prunable ') for x in fields)
        entries.append({
            'wt': wt,
            'path': path,
            'is_main': idx == 0,
            'branch': branch,
            'head': head,
            'detached': detached,
            'locked': locked,
            'prunable': prunable,
        })
    return entries


def is_worktree_dirty(wt_path):
    try:
        return bool(git('status', '--porcelain', cwd=wt_path))
    except (subprocess.CalledProcessError, FileNotFoundError, OSError):
        return 'unknown'


def has_in_flight_git_op(wt_path):
    try:
        git_dir_raw = git('rev-parse', '--git-dir', cwd=wt_path)
    except (subprocess.CalledProcessError, FileNotFoundError, OSError):
        return False, None
    git_dir = Path(git_dir_raw)
    if not git_dir.is_absolute():
        git_dir = wt_path / git_dir
    for marker in ('MERGE_HEAD', 'CHERRY_PICK_HEAD', 'REVERT_HEAD', 'BISECT_LOG', 'rebase-merge', 'rebase-apply'):
        if (git_dir / marker).exists():
            return True, f'in-flight git operation ({marker})'
    return False, None


def is_path_in_use_by_process(wt_path):
    # Check if our own cwd is inside wt_path, and on POSIX run lsof +D if available.
    try:
        cwd = Path.cwd().resolve()
        target = wt_path.resolve()
        if cwd == target or target in cwd.parents:
            return True, 'current working directory is inside worktree'
    except OSError:
        pass
    lsof = shutil.which('lsof')
    if lsof and wt_path.is_dir():
        try:
            res = subprocess.run(
                [lsof, '+D', str(wt_path)],
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                timeout=5,
            )
            if res.returncode == 0 and res.stdout.strip():
                return True, 'open file handles detected by lsof'
        except (subprocess.SubprocessError, OSError):
            pass
    return False, None


def count_in_use_worktrees(project):
    in_use = []
    for entry in list_worktrees(project):
        if entry['is_main']:
            continue
        if is_fixed_branch(entry['branch']):
            continue
        in_use.append(entry['wt'])
    return len(in_use), in_use


def is_ancestor(project, ref, target_ref):
    return subprocess.run(
        ['git', 'merge-base', '--is-ancestor', ref, target_ref],
        cwd=project,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    ).returncode == 0


def commit_age_days(project, ref, now_ts):
    try:
        ts = int(git('log', '-1', '--format=%ct', ref, cwd=project))
        return round(max(0.0, (now_ts - ts) / 86400.0), 2)
    except (subprocess.CalledProcessError, ValueError):
        return None


def commits_behind(project, ref, base_ref):
    try:
        return int(git('rev-list', '--count', f'{ref}..{base_ref}', cwd=project))
    except (subprocess.CalledProcessError, ValueError):
        return None


def is_pinned(registries, wt=None, branch=None):
    now = dt.datetime.now(dt.timezone.utc)
    candidates = []
    if wt and wt in registries:
        candidates.append(registries[wt])
    if branch:
        candidates.extend(reg for reg in registries.values() if reg.get('branch') == branch)
    for reg in candidates:
        request = reg.get('retain_request') or {}
        if request.get('approval') != 'approved':
            continue
        try:
            until = dt.datetime.fromisoformat(request['until'].replace('Z', '+00:00'))
        except (KeyError, TypeError, ValueError):
            continue
        if until > now:
            return True, request.get('reason') or 'approved retention'
    return False, ''


def find_registry_for_branch(registries, branch):
    for wt_name, reg in registries.items():
        if reg.get('branch') == branch:
            return wt_name, reg
    return None, None


def reconcile_report(project):
    """Read-only registry × Git worktree × canonical-directory reconciliation."""
    entries = list_worktrees(project)
    registries = load_all_registries(project)
    linked_by_path = {e['path'].resolve(): e for e in entries}
    directory = project / '.stand' / 'worktrees'
    findings = []

    for entry in entries:
        if entry['is_main']:
            continue
        reg = registries.get(entry['wt'])
        if not reg:
            findings.append((entry['wt'], 'git-only', str(entry['path']), 'unregistered Git worktree; inspect and claim, never auto-delete'))
        elif reg.get('branch') != entry['branch']:
            findings.append((entry['wt'], 'registry-drift', str(entry['path']), f"registry branch={reg.get('branch')!r}, Git branch={entry['branch']!r}; review before repair"))
        if reg and (not reg.get('purpose') or not reg.get('task_id') or not reg.get('owner') or not reg.get('session_id')):
            findings.append((entry['wt'], 'missing-ownership', str(entry['path']), 'purpose/task/owner/session incomplete; assign explicitly before use'))
        canonical = directory / entry['wt']
        if entry['path'].resolve() != canonical.resolve():
            findings.append((entry['wt'], 'path-drift', str(entry['path']), f'expected canonical path {canonical}; do not move automatically'))

    for key, reg in registries.items():
        if key not in {e['wt'] for e in entries if not e['is_main']}:
            findings.append((key, 'registry-only', reg.get('path', ''), 'no linked Git worktree; retain tombstone and inspect before action'))

    if directory.is_symlink():
        findings.append(('.', 'unsafe-directory', str(directory), 'canonical worktree directory is a symlink; do not traverse'))
    elif directory.is_dir():
        for child in sorted(directory.iterdir()):
            if child.is_symlink():
                findings.append((child.name, 'symlink', str(child), f'symlink target metadata={os.readlink(child)}; never follow'))
            elif child.is_dir() and child.resolve() not in linked_by_path:
                findings.append((child.name, 'directory-only', str(child), 'directory is not a registered Git worktree; quarantine/claim manually'))

    return entries, findings


def cmd_status(project, base_ref='feat/base', stale_days=DEFAULT_STALE_DAYS, drift_commits=DEFAULT_DRIFT_COMMITS, as_json=False):
    now_ts = time.time()
    registries = load_all_registries(project)
    base_exists = subprocess.run(
        ['git', 'show-ref', '--verify', '--quiet', f'refs/heads/{base_ref}'],
        cwd=project,
    ).returncode == 0
    worktrees = list_worktrees(project)
    checked_out_branches = {e['branch'] for e in worktrees if e['branch']}

    wt_reports = []
    in_use_count = 0
    for entry in worktrees:
        if entry['is_main']:
            continue
        wt = entry['wt']
        branch = entry['branch']
        if not is_fixed_branch(branch):
            in_use_count += 1
        reg = registries.get(wt) or {}
        pinned = bool(reg.get('pin', False))
        dirty = is_worktree_dirty(entry['path'])
        in_flight, in_flight_reason = has_in_flight_git_op(entry['path'])
        ref_for_git = branch if branch else entry['head']
        merged = bool(base_exists and branch is not None and not is_fixed_branch(branch) and is_ancestor(project, branch, base_ref))
        age_days = commit_age_days(project, ref_for_git, now_ts) if ref_for_git != '?' else None
        behind = commits_behind(project, ref_for_git, base_ref) if (base_exists and ref_for_git != '?' and not is_fixed_branch(branch)) else None

        flags = []
        if entry['detached']:
            flags.append('detached_orphan')
        if merged:
            flags.append('merged_hanging')
        if not entry['detached'] and not merged and not pinned and age_days is not None and age_days > stale_days:
            flags.append('stale')
        if not entry['detached'] and not merged and not pinned and behind is not None and behind > drift_commits:
            flags.append('drifted')
        if pinned:
            flags.append('pinned')

        wt_reports.append({
            'wt': wt,
            'path': str(entry['path']),
            'branch': branch,
            'head': entry['head'],
            'detached': entry['detached'],
            'dirty': dirty,
            'in_flight': in_flight_reason if in_flight else None,
            'merged': merged,
            'age_days': age_days,
            'behind_commits': behind,
            'pin': pinned,
            'pin_reason': reg.get('pin_reason', ''),
            'purpose': reg.get('purpose', ''),
            'task_id': reg.get('task_id', ''),
            'state': reg.get('state', 'unregistered'),
            'flags': flags,
        })

    branch_reports = []
    raw_branches = git('for-each-ref', '--format=%(refname:short)\t%(objectname)', 'refs/heads/', cwd=project)
    for line in raw_branches.splitlines():
        if not line.strip():
            continue
        bname, bsha = line.split('\t', 1)
        if is_fixed_branch(bname) or bname in checked_out_branches:
            continue
        _, reg = find_registry_for_branch(registries, bname)
        reg = reg or {}
        pinned = bool(reg.get('pin', False))
        merged = bool(base_exists and is_ancestor(project, bname, base_ref))
        age_days = commit_age_days(project, bname, now_ts)
        behind = commits_behind(project, bname, base_ref) if base_exists else None
        flags = []
        if merged:
            flags.append('merged_hanging')
        if not merged and not pinned and age_days is not None and age_days > stale_days:
            flags.append('stale')
        if not merged and not pinned and behind is not None and behind > drift_commits:
            flags.append('drifted')
        if pinned:
            flags.append('pinned')
        branch_reports.append({
            'branch': bname,
            'head': bsha,
            'merged': merged,
            'age_days': age_days,
            'behind_commits': behind,
            'pin': pinned,
            'purpose': reg.get('purpose', ''),
            'task_id': reg.get('task_id', ''),
            'state': reg.get('state', 'unregistered'),
            'flags': flags,
        })

    summary = {
        'base_ref': base_ref,
        'base_exists': base_exists,
        'in_use_worktrees': in_use_count,
        'cap': MAX_IN_USE_WORKTREES,
        'over_cap': in_use_count > MAX_IN_USE_WORKTREES,
        'merged_hanging': sum(1 for r in wt_reports if 'merged_hanging' in r['flags']) + sum(1 for r in branch_reports if 'merged_hanging' in r['flags']),
        'detached_orphan': sum(1 for r in wt_reports if 'detached_orphan' in r['flags']),
        'stale': sum(1 for r in wt_reports if 'stale' in r['flags']) + sum(1 for r in branch_reports if 'stale' in r['flags']),
        'drifted': sum(1 for r in wt_reports if 'drifted' in r['flags']) + sum(1 for r in branch_reports if 'drifted' in r['flags']),
        'pinned': sum(1 for r in wt_reports if r['pin']) + sum(1 for r in branch_reports if r['pin']),
    }

    payload = {'summary': summary, 'worktrees': wt_reports, 'unlinked_branches': branch_reports}
    if as_json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        cap_tag = ' OVER_CAP' if summary['over_cap'] else ''
        print(
            f"Status (base={base_ref}): in_use={summary['in_use_worktrees']}/{summary['cap']}{cap_tag} "
            f"merged_hanging={summary['merged_hanging']} detached={summary['detached_orphan']} "
            f"stale={summary['stale']} drifted={summary['drifted']} pinned={summary['pinned']}"
        )
        for r in wt_reports:
            flags_str = ','.join(r['flags']) if r['flags'] else 'ok'
            purpose_str = f" purpose={r['purpose']!r}" if r['purpose'] else ''
            print(
                f"  WT {r['wt']} branch={r['branch'] or '(detached)'} dirty={r['dirty']} "
                f"age={r['age_days']}d behind={r['behind_commits']} flags=[{flags_str}]{purpose_str}"
            )
        for r in branch_reports:
            flags_str = ','.join(r['flags']) if r['flags'] else 'ok'
            print(
                f"  BR {r['branch']} age={r['age_days']}d behind={r['behind_commits']} flags=[{flags_str}]"
            )
    return 0


def cmd_gc(project, base_ref='feat/base', apply=False, include_detached=False, ttl_days=TTL_DAYS, registry_ttl_days=TTL_DAYS):
    now_ts = time.time()
    registries = load_all_registries(project)
    base_sha = git('rev-parse', '--verify', f'refs/heads/{base_ref}^{{commit}}', cwd=project)
    worktrees = list_worktrees(project)
    checked_out_branches = {e['branch'] for e in worktrees if e['branch']}

    wt_actions = []
    branch_actions = []
    skipped = []

    for entry in worktrees:
        if entry['is_main']:
            continue
        wt = entry['wt']
        branch = entry['branch']
        if is_fixed_branch(branch):
            continue

        pinned, pin_reason = is_pinned(registries, wt=wt, branch=branch)
        if entry['detached']:
            if not include_detached:
                continue
            if pinned:
                skipped.append(('worktree', wt, f'pinned ({pin_reason})'))
                continue
            dirty = is_worktree_dirty(entry['path'])
            if dirty is True or dirty == 'unknown':
                skipped.append(('worktree', wt, f'dirty={dirty}'))
                continue
            in_flight, reason = has_in_flight_git_op(entry['path'])
            if in_flight:
                skipped.append(('worktree', wt, reason))
                continue
            in_use, use_reason = is_path_in_use_by_process(entry['path'])
            if in_use:
                skipped.append(('worktree', wt, use_reason))
                continue
            wt_actions.append(('detached', entry))
            continue

        if not is_ancestor(project, branch, base_sha):
            reg = registries.get(wt) or {}
            try:
                wt_ttl = float(reg.get('ttl_days', ttl_days))
            except (TypeError, ValueError):
                wt_ttl = float(ttl_days)
            age_days = commit_age_days(project, branch, now_ts)
            if age_days is None or age_days <= wt_ttl:
                continue
            if pinned:
                skipped.append(('worktree (ttl)', f'{wt} ({branch})', f'pinned ({pin_reason})'))
                continue
            dirty = is_worktree_dirty(entry['path'])
            if dirty is True or dirty == 'unknown':
                skipped.append(('worktree (ttl)', f'{wt} ({branch})', f'dirty={dirty}'))
                continue
            in_flight, reason = has_in_flight_git_op(entry['path'])
            if in_flight:
                skipped.append(('worktree (ttl)', f'{wt} ({branch})', reason))
                continue
            in_use, use_reason = is_path_in_use_by_process(entry['path'])
            if in_use:
                skipped.append(('worktree (ttl)', f'{wt} ({branch})', use_reason))
                continue
            wt_actions.append(('ttl_branch_only', entry))
            continue
        if pinned:
            skipped.append(('worktree+branch', f'{wt} ({branch})', f'pinned ({pin_reason})'))
            continue
        dirty = is_worktree_dirty(entry['path'])
        if dirty is True or dirty == 'unknown':
            skipped.append(('worktree+branch', f'{wt} ({branch})', f'dirty={dirty}'))
            continue
        in_flight, reason = has_in_flight_git_op(entry['path'])
        if in_flight:
            skipped.append(('worktree+branch', f'{wt} ({branch})', reason))
            continue
        in_use, use_reason = is_path_in_use_by_process(entry['path'])
        if in_use:
            skipped.append(('worktree+branch', f'{wt} ({branch})', use_reason))
            continue
        wt_actions.append(('merged', entry))

    raw_branches = git('for-each-ref', '--format=%(refname:short)', 'refs/heads/', cwd=project)
    for bname in raw_branches.splitlines():
        bname = bname.strip()
        if not bname or is_fixed_branch(bname) or bname in checked_out_branches:
            continue
        if not is_ancestor(project, bname, base_sha):
            continue
        pinned, pin_reason = is_pinned(registries, branch=bname)
        if pinned:
            skipped.append(('branch', bname, f'pinned ({pin_reason})'))
            continue
        branch_actions.append(bname)

    for kind, target_name, reason in skipped:
        print(f'SKIP {kind} {target_name}: {reason}')

    mode = 'DELETE' if apply else 'DRY-RUN'
    removed_wts = 0
    removed_branches = 0
    for kind, entry in wt_actions:
        wt = entry['wt']
        branch = entry['branch']
        if kind == 'detached':
            print(f'{mode} detached worktree {wt} ({entry["path"]})')
            if apply:
                subprocess.run(['git', 'worktree', 'remove', str(entry['path'])], cwd=project, check=True)
                removed_wts += 1
        elif kind == 'ttl_branch_only':
            print(f'{mode} ttl-expired worktree {wt} ({entry["path"]}); keeping branch {branch} (branch_only)')
            if apply:
                subprocess.run(['git', 'worktree', 'remove', str(entry['path'])], cwd=project, check=True)
                removed_wts += 1
                reg = read_registry(project, wt)
                if reg is None:
                    reg = {'wt': wt, 'branch': branch, 'purpose': '', 'task_id': '', 'base_ref': base_ref}
                reg['state'] = 'branch_only'
                reg['demoted_at'] = dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')
                write_registry(project, wt, reg)
        else:
            print(f'{mode} merged worktree {wt} ({entry["path"]}) and branch {branch}')
            if apply:
                subprocess.run(['git', 'worktree', 'remove', str(entry['path'])], cwd=project, check=True)
                subprocess.run(['git', 'branch', '-d', branch], cwd=project, check=True)
                removed_wts += 1
                removed_branches += 1
                reg = read_registry(project, wt)
                if reg is not None:
                    reg['state'] = 'merged'
                    reg['merged_at'] = dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')
                    write_registry(project, wt, reg)

    for bname in branch_actions:
        print(f'{mode} merged branch {bname}')
        if apply:
            subprocess.run(['git', 'branch', '-d', bname], cwd=project, check=True)
            removed_branches += 1
            wt_name, reg = find_registry_for_branch(registries, bname)
            if wt_name and reg is not None:
                reg['state'] = 'merged'
                reg['merged_at'] = dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')
                write_registry(project, wt_name, reg)

    # Clean up expired archived registry files whose worktree and branch are already gone.
    now_ts = time.time()
    rdir = registry_dir(project)
    if rdir.is_dir() and not rdir.is_symlink():
        for p in sorted(rdir.glob('*.json')):
            if p.is_symlink() or not p.is_file():
                continue
            try:
                reg = json.loads(p.read_text(encoding='utf-8'))
            except (OSError, ValueError):
                continue
            if reg.get('state') != 'merged' or reg.get('pin'):
                continue
            wt_exists = (project / '.stand' / 'worktrees' / p.stem).exists()
            bname = reg.get('branch')
            branch_exists = bool(bname and subprocess.run(
                ['git', 'show-ref', '--verify', '--quiet', f'refs/heads/{bname}'],
                cwd=project,
            ).returncode == 0)
            if wt_exists or branch_exists:
                continue
            if now_ts - p.stat().st_mtime > registry_ttl_days * 86400:
                print(f'{mode} expired registry {p.name}')
                if apply:
                    p.unlink()

    if apply:
        print(f'GC applied: removed_worktrees={removed_wts} removed_branches={removed_branches} skipped={len(skipped)}')
    else:
        print(
            f'GC dry-run: would_remove_worktrees={len(wt_actions)} '
            f'would_remove_branches={sum(1 for k, _ in wt_actions if k == "merged") + len(branch_actions)} '
            f'skipped={len(skipped)} (pass --apply to delete)'
        )
    return 0


def cmd_land(project, wt, target=None, dry_run=False, gate_cmd=None):
    wt = name(wt)
    entries = {e['wt']: e for e in list_worktrees(project) if not e['is_main']}
    if wt not in entries:
        raise ValueError(f'linked worktree not found: {wt}')
    entry = entries[wt]
    target_wt = entry['path']
    branch = entry['branch']
    if not branch or entry['detached']:
        raise ValueError(f'worktree {wt} is detached; cannot land')
    if is_fixed_branch(branch):
        raise ValueError(f'cannot land fixed branch: {branch}')

    reg = read_registry(project, wt)
    target_branch = target or (reg.get('base_ref') if reg and reg.get('base_ref') else 'feat/base')
    if target_branch not in ('feat/base', 'main'):
        raise ValueError(f'invalid land target: {target_branch}')
    if target_branch == 'main' and not branch.startswith('bug/'):
        raise ValueError('only bug/* hotfixes may land to main')

    dirty = is_worktree_dirty(target_wt)
    if dirty is True or dirty == 'unknown':
        raise ValueError(f'worktree {wt} is not clean (dirty={dirty}); commit or discard changes first')
    in_flight, reason = has_in_flight_git_op(target_wt)
    if in_flight:
        raise ValueError(f'worktree {wt} has {reason}')

    target_sha = git('rev-parse', '--verify', f'refs/heads/{target_branch}^{{commit}}', cwd=project)
    mb = git('merge-base', branch, target_sha, cwd=project)
    if not mb:
        raise ValueError(f'no common merge-base between {branch} and {target_branch}')

    pinned, pin_reason = is_pinned({wt: reg} if reg else {}, wt=wt, branch=branch)

    if dry_run:
        # Check conflict-free mergeability without touching working tree when git supports merge-tree --write-tree.
        mt = subprocess.run(
            ['git', 'merge-tree', '--write-tree', target_branch, branch],
            cwd=project,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        if mt.returncode == 1:
            raise ValueError(f'dry-run merge conflict between {branch} and {target_branch}')
        action = f'keep worktree and branch (pinned: {pin_reason})' if pinned else 'remove worktree and delete branch'
        gate_note = f' gate={gate_cmd!r}' if gate_cmd else ''
        print(f'DRY-RUN land {wt}: {branch} -> {target_branch} (--no-ff){gate_note}; cleanup: {action}')
        return 0

    # Never checkout or merge in the primary checkout: the target branch may be
    # checked out by another worktree. Stage the exact observed target tip in a
    # disposable, isolated worktree and run both merge and gates there.
    current_target_sha = git('rev-parse', '--verify', f'refs/heads/{target_branch}^{{commit}}', cwd=project)
    if current_target_sha != target_sha:
        raise ValueError(f'target branch changed during land preflight: {target_branch}')
    with tempfile.TemporaryDirectory(prefix='stand-wt-land-') as temp_dir:
        merge_wt = Path(temp_dir) / 'target'
        subprocess.run(['git', 'worktree', 'add', '--detach', str(merge_wt), target_sha], cwd=project, check=True)
        try:
            merge_proc = subprocess.run(
                ['git', 'merge', '--no-ff', '--no-edit', branch],
                cwd=merge_wt,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
            )
            if merge_proc.returncode != 0:
                subprocess.run(['git', 'merge', '--abort'], cwd=merge_wt, stderr=subprocess.DEVNULL)
                raise ValueError(f'merge conflict landing {branch} into {target_branch}: {merge_proc.stdout.strip()}')

            if gate_cmd:
                gate_proc = subprocess.run(gate_cmd, shell=True, cwd=merge_wt)
                if gate_proc.returncode != 0:
                    raise ValueError(f'merge gate failed with exit {gate_proc.returncode}; worktree and branch retained')

            merged_sha = git('rev-parse', 'HEAD', cwd=merge_wt)
            current_target_sha = git('rev-parse', '--verify', f'refs/heads/{target_branch}^{{commit}}', cwd=project)
            if current_target_sha != target_sha:
                raise ValueError(f'target branch changed during land validation: {target_branch}')
            git('update-ref', f'refs/heads/{target_branch}', merged_sha, target_sha, cwd=project)
        finally:
            subprocess.run(['git', 'worktree', 'remove', '--force', str(merge_wt)], cwd=project, check=False)

    now_iso = dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')
    # The target ref now contains the source commits, so branch -d can verify ancestry.
    if pinned:
        if reg is not None:
            reg['state'] = 'merged'
            reg['merged_at'] = now_iso
            write_registry(project, wt, reg)
        print(f'LANDED {wt} ({branch} -> {target_branch}); kept worktree and branch (pinned: {pin_reason})')
        return 0

    # Three preconditions before reclaiming worktree & branch.
    skip_reason = None
    d = is_worktree_dirty(target_wt)
    if d is True or d == 'unknown':
        skip_reason = f'dirty={d}'
    else:
        inf, r = has_in_flight_git_op(target_wt)
        if inf:
            skip_reason = r
        else:
            inu, ur = is_path_in_use_by_process(target_wt)
            if inu:
                skip_reason = ur

    if skip_reason:
        if reg is not None:
            reg['state'] = 'merged_pending_clean'
            reg['merged_at'] = now_iso
            write_registry(project, wt, reg)
        print(f'LANDED {wt} ({branch} -> {target_branch}); skipped cleanup: {skip_reason}')
        return 0

    subprocess.run(['git', 'worktree', 'remove', str(target_wt)], cwd=project, check=True)
    source_tip = git('rev-parse', f'refs/heads/{branch}^{{commit}}', cwd=project)
    if subprocess.run(['git', 'merge-base', '--is-ancestor', source_tip, merged_sha], cwd=project).returncode != 0:
        raise ValueError(f'source branch {branch} is not merged into {target_branch}; refusing deletion')
    subprocess.run(['git', 'update-ref', '-d', f'refs/heads/{branch}', source_tip], cwd=project, check=True)
    if reg is not None:
        reg['state'] = 'merged'
        reg['merged_at'] = now_iso
        write_registry(project, wt, reg)
    print(f'LANDED {wt} ({branch} -> {target_branch}); removed worktree and deleted branch')
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', '--project', type=Path, help='project checkout path (default: current working directory); resolves its primary checkout')
    sub = parser.add_subparsers(dest='command', required=True)
    p = sub.add_parser('new'); p.add_argument('name', type=name); p.add_argument('--branch'); p.add_argument('--base', default='feat/base'); p.add_argument('--target', default='feat/base')
    p.add_argument('--backend', choices=('native', 'cow'), default='native', help='worktree population backend (default: native, the historic behaviour)')
    p.add_argument('--purpose', default=None, help='short description of what this worktree is for')
    p.add_argument('--task', default='', help='associated task id (e.g. task-3548)')
    p.add_argument('--owner', default='', help='owner session or agent id')
    p.add_argument('--session', default='', help='owning session id')
    p.add_argument('--ttl-days', type=float, default=TTL_DAYS, help=f'branch/worktree TTL in days (default: {TTL_DAYS})')
    p.add_argument('--pin', action='store_true', help='deprecated; retention requires a separate approved pin-request')
    p.add_argument('--pin-reason', default='', help='deprecated; use pin-request --reason')
    p.add_argument('--emergency', action='store_true', help=f'override the {MAX_IN_USE_WORKTREES}-worktree cap in an emergency')
    p.add_argument('--emergency-reason', default='', help='reason for an over-cap worktree')
    p.add_argument('--emergency-until', default='', help='ISO date/time when the over-cap exception expires')
    sub.add_parser('list')
    p = sub.add_parser('status'); p.add_argument('--base', default='feat/base'); p.add_argument('--stale-days', type=float, default=DEFAULT_STALE_DAYS); p.add_argument('--drift-commits', type=int, default=DEFAULT_DRIFT_COMMITS); p.add_argument('--json', action='store_true')
    p = sub.add_parser('gc'); p.add_argument('--base', default='feat/base'); p.add_argument('--apply', action='store_true'); p.add_argument('--dry-run', action='store_true'); p.add_argument('--include-detached', action='store_true'); p.add_argument('--ttl-days', type=float, default=TTL_DAYS); p.add_argument('--registry-ttl-days', type=float, default=TTL_DAYS)
    p = sub.add_parser('land'); p.add_argument('name', type=name); p.add_argument('--target', default=None); p.add_argument('--dry-run', action='store_true'); p.add_argument('--gate-cmd', default=None)
    p = sub.add_parser('reconcile', help='read-only registry, Git worktree and canonical-directory comparison'); p.add_argument('--check', action='store_true', help='emit differences without changing files or refs')
    p = sub.add_parser('pin-request', help='request retention; never grants pin by itself'); p.add_argument('name', type=name); p.add_argument('--reason', required=True); p.add_argument('--until', required=True); p.add_argument('--applicant', required=True)
    p = sub.add_parser('claim', help='claim an orphaned worktree'); p.add_argument('name', type=name); p.add_argument('--owner', required=True); p.add_argument('--session', required=True)
    p = sub.add_parser('orphan', help='list worktrees whose owning session heartbeat is older than grace'); p.add_argument('--grace-hours', type=float, default=2)
    p = sub.add_parser('heartbeat', help='update owning-session liveness timestamp'); p.add_argument('name', type=name); p.add_argument('--session', required=True)
    p = sub.add_parser('archive-dirty', help='create a read-only tar archive of dirty worktree contents'); p.add_argument('name', type=name)
    p = sub.add_parser('audit'); p.add_argument('name', nargs='?', type=name)
    p = sub.add_parser('clean'); p.add_argument('--ttl-days', type=float, default=TTL_DAYS); p.add_argument('--apply', action='store_true'); p.add_argument('--force', action='store_true'); p.add_argument('--dry-run', action='store_true')
    args = parser.parse_args()
    if args.root is not None:
        os.chdir(args.root)
    project = root(); tmp = project / '.stand' / 'tmp'
    if args.command == 'new':
        if args.purpose is not None and not args.purpose.strip():
            raise ValueError('--purpose must be non-empty when provided')
        if args.ttl_days <= 0:
            raise ValueError('--ttl-days must be positive')
        purpose = args.purpose.strip() if args.purpose is not None else ''
        if not purpose:
            raise ValueError('--purpose is required')
        if not args.task.strip() or not args.owner.strip() or not args.session.strip():
            raise ValueError('--task, --owner, and --session are required')
        emergency_until = None
        if args.emergency:
            if not args.emergency_reason.strip() or not args.emergency_until.strip():
                raise ValueError('--emergency requires --emergency-reason and --emergency-until')
            try:
                emergency_until = dt.datetime.fromisoformat(args.emergency_until.replace('Z', '+00:00'))
            except ValueError as exc:
                raise ValueError('--emergency-until must be an ISO date/time') from exc
            if emergency_until <= dt.datetime.now(dt.timezone.utc):
                raise ValueError('--emergency-until must be in the future')
        elif args.emergency_reason or args.emergency_until:
            raise ValueError('--emergency-reason/--emergency-until require --emergency')
        if args.pin or args.pin_reason.strip():
            raise ValueError('--pin is not self-approval; submit a retain request with pin-request')
        in_use_count, _ = count_in_use_worktrees(project)
        if args.emergency and in_use_count < MAX_IN_USE_WORKTREES:
            raise ValueError('--emergency is only allowed when the worktree cap is exceeded')
        if in_use_count >= MAX_IN_USE_WORKTREES:
            if not args.emergency:
                raise ValueError(
                    f'in-use worktree cap reached ({in_use_count}/{MAX_IN_USE_WORKTREES}): '
                    'clean up merged/stale trees with `stand-wt.py gc --apply` first, or pass --emergency to override'
                )
            print(f'WARNING: bypassing in-use worktree cap ({in_use_count}/{MAX_IN_USE_WORKTREES}) via --emergency')
        if is_worktree_dirty(project) is True:
            print('WARNING: primary checkout has uncommitted changes (WIP); keep worktree isolation clean')
        target = project / '.stand' / 'worktrees' / args.name
        branch = args.branch or 'feat/' + args.name
        if not re.fullmatch(r'(feat|bug)/.+', branch) or branch == 'feat/base' or subprocess.run(['git', 'check-ref-format', 'refs/heads/' + branch], cwd=project).returncode:
            raise ValueError('new development branches must use feat/* or bug/*; feat/base is reserved')
        if (args.base, args.target) != ('feat/base', 'feat/base') and not (branch.startswith('bug/') and (args.base, args.target) == ('main', 'main')):
            raise ValueError('only bug/* hotfixes may use --base main --target main; otherwise use feat/base')
        base = git('rev-parse', '--verify', 'refs/heads/' + args.base + '^{commit}', cwd=project)
        exists = subprocess.run(['git', 'show-ref', '--verify', '--quiet', 'refs/heads/' + branch], cwd=project).returncode == 0
        if exists and git('merge-base', branch, base, cwd=project) != base:
            raise ValueError(f'merge-base({branch}, {args.base}) is not {base}')
        if exists and args.base == 'main':
            raise ValueError('hotfix creation requires a new branch to record its main baseline')
        target.parent.mkdir(parents=True, exist_ok=True)

        def native_add():
            # Branch existence is re-read here, not taken from the pre-check above: a COW
            # build that falls back may already have created the branch, and re-adding then
            # means "check out the existing branch" rather than "-b" onto it.
            has = subprocess.run(['git', 'show-ref', '--verify', '--quiet', 'refs/heads/' + branch], cwd=project).returncode == 0
            subprocess.run(['git', 'worktree', 'add', str(target)] + ([branch] if has else ['-b', branch, base]), cwd=project, check=True)

        cow = cow_backend()
        if args.backend == 'cow':
            outcome = cow.create(project, target, native_add, branch=branch, exists=exists, base_sha=base)
        else:
            native_add()
            outcome = cow.Rcow('native')
        if outcome.backend == 'cow':
            print(f'Backend: cow tree={outcome.tree} seed={outcome.seed} elapsed={outcome.elapsed_ms}ms')
        else:
            print(f'Backend: native' + (f' (fallback: {outcome.reason})' if outcome.reason else ''))
        if git('merge-base', branch, base, cwd=project) != base:
            raise ValueError(f'merge-base({branch}, {args.base}) validation failed')
        # Delivery-time verification (content, HEAD tree, index, cleanliness, exec bits,
        # symlinks) runs for BOTH backends: the COW path is only trusted because it is checked.
        if outcome.verified:
            problems = []  # create() proved equivalence for this tree already
        else:
            problems, _ = cow.verify(project, target, git('rev-parse', f'refs/heads/{branch}^{{tree}}', cwd=project))
        if problems:
            cow.discard(project, target)
            raise ValueError('post-build verification failed: ' + '; '.join(problems[:3]))
        cow.record(project, args.name, outcome)
        print(f'Base verified: merge-base({branch}, {args.base}) = {base}')
        if args.base == 'main':
            print(f'Hotfix audit: include this line in the MR description: Hotfix-Main-Baseline: {base} (author approval required)')
        for part in ('delivery', 'evidence'):
            (tmp / args.name / part).mkdir(parents=True, exist_ok=True)
        if args.base == 'main':
            (tmp / args.name / 'evidence' / 'hotfix-main-baseline.txt').write_text(f'Hotfix-Main-Baseline: {base}\n', encoding='utf-8')
        audit(project, args.name)
        reg_path = write_registry(project, args.name, {
            'wt': args.name,
            'branch': branch,
            'purpose': purpose,
            'task_id': args.task.strip(),
            'owner': args.owner.strip(),
            'session_id': args.session.strip(),
            'emergency_reason': args.emergency_reason.strip(),
            'emergency_until': emergency_until.isoformat() if emergency_until else '',
            'base_ref': args.base,
            'base_sha': base,
            'created_at': dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds'),
            'ttl_days': args.ttl_days,
            'state': 'active',
            'pin': bool(args.pin),
            'pin_reason': args.pin_reason.strip(),
        })
        print(f'Created {target}; artifacts {tmp / args.name}; registry {reg_path}')
    elif args.command == 'status':
        return cmd_status(
            project,
            base_ref=args.base,
            stale_days=args.stale_days,
            drift_commits=args.drift_commits,
            as_json=args.json,
        )
    elif args.command == 'gc':
        if args.apply and args.dry_run:
            raise ValueError('conflicting --apply and --dry-run')
        return cmd_gc(
            project,
            base_ref=args.base,
            apply=args.apply,
            include_detached=args.include_detached,
            ttl_days=args.ttl_days,
            registry_ttl_days=args.registry_ttl_days,
        )
    elif args.command == 'land':
        return cmd_land(
            project,
            args.name,
            target=args.target,
            dry_run=args.dry_run,
            gate_cmd=args.gate_cmd,
        )
    elif args.command == 'heartbeat':
        reg = read_registry(project, args.name)
        if not reg or reg.get('session_id') != args.session:
            raise ValueError('session does not own this worktree')
        reg['last_heartbeat_at'] = dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')
        write_registry(project, args.name, reg)
        print(f'HEARTBEAT {args.name} session={args.session}')
    elif args.command == 'claim':
        reg = read_registry(project, args.name)
        if not reg:
            raise ValueError(f'registry not found for worktree {args.name}')
        entry = next((e for e in list_worktrees(project) if not e['is_main'] and e['wt'] == args.name), None)
        if not entry:
            raise ValueError(f'linked worktree not found: {args.name}')
        reg['owner'] = args.owner.strip()
        reg['session_id'] = args.session.strip()
        reg['last_heartbeat_at'] = dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')
        reg['claimed_at'] = reg['last_heartbeat_at']
        write_registry(project, args.name, reg)
        print(f'CLAIMED {args.name} owner={reg["owner"]} session={reg["session_id"]}')
    elif args.command == 'orphan':
        if args.grace_hours < 0:
            raise ValueError('--grace-hours must be non-negative')
        cutoff = dt.datetime.now(dt.timezone.utc) - dt.timedelta(hours=args.grace_hours)
        registries = load_all_registries(project)
        count = 0
        for entry in list_worktrees(project):
            if entry['is_main']:
                continue
            reg = registries.get(entry['wt'], {})
            stamp = reg.get('last_heartbeat_at') or reg.get('created_at')
            try:
                last_seen = dt.datetime.fromisoformat(stamp.replace('Z', '+00:00')) if stamp else None
                if last_seen and last_seen.tzinfo is None:
                    last_seen = last_seen.replace(tzinfo=dt.timezone.utc)
            except (TypeError, ValueError):
                last_seen = None
            if not last_seen or last_seen <= cutoff:
                reason = 'missing liveness timestamp' if not last_seen else f'heartbeat older than {args.grace_hours:g}h'
                print(f'ORPHAN-CANDIDATE {entry["wt"]} owner={reg.get("owner", "unassigned")} session={reg.get("session_id", "unassigned")} reason={reason}; claim or archive, no automatic removal')
                count += 1
        print(f'ORPHAN candidates={count}; recognition only, no automatic removal')
        return 1 if count else 0
    elif args.command == 'archive-dirty':
        entry = next((e for e in list_worktrees(project) if not e['is_main'] and e['wt'] == args.name), None)
        if not entry:
            raise ValueError(f'linked worktree not found: {args.name}')
        if is_worktree_dirty(entry['path']) is not True:
            raise ValueError('archive-dirty requires a dirty worktree')
        archive_root = project / '.stand' / 'archive' / 'orphan'
        archive_root.mkdir(parents=True, exist_ok=True)
        destination = archive_root / f'{args.name}-{dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")}.tar.gz'
        with tarfile.open(destination, 'w:gz') as archive:
            for child in sorted(entry['path'].iterdir()):
                archive.add(child, arcname=child.name, recursive=True)
        digest_value = hashlib.sha256(destination.read_bytes()).hexdigest()
        reg = read_registry(project, args.name) or {'wt': args.name}
        reg['dirty_archive'] = {'path': str(destination.relative_to(project)), 'sha256': digest_value, 'created_at': dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds'), 'retain_days': 30, 'read_only': True}
        write_registry(project, args.name, reg)
        print(f'ARCHIVED read-only {destination} sha256={digest_value} retain_days=30; source worktree unchanged')
    elif args.command == 'pin-request':
        reg = read_registry(project, args.name)
        if not reg:
            raise ValueError(f'registry not found for worktree {args.name}')
        if not args.reason.strip() or not args.applicant.strip():
            raise ValueError('pin request requires non-empty reason and applicant')
        try:
            until = dt.datetime.fromisoformat(args.until.replace('Z', '+00:00'))
        except ValueError as exc:
            raise ValueError('--until must be an ISO date/time') from exc
        if until <= dt.datetime.now(dt.timezone.utc):
            raise ValueError('--until must be in the future')
        if not reg.get('purpose'):
            raise ValueError('worktree purpose must be recorded before requesting retention')
        reg['retain_request'] = {'reason': args.reason.strip(), 'purpose': reg['purpose'], 'until': until.isoformat(), 'applicant': args.applicant.strip(), 'approval': 'pending'}
        write_registry(project, args.name, reg)
        print(f'RETAIN REQUESTED {args.name}; approval=pending; requires author confirmation')
    elif args.command == 'reconcile':
        entries, findings = reconcile_report(project)
        print(f"RECONCILE read-only worktrees={len(entries)} differences={len(findings)}")
        if not findings:
            print('No differences found.')
        for wt, kind, path, action in findings:
            print(f'[{kind}] {wt} path={path} owner=unassigned disposition="{action}"')
        return 1 if args.check and findings else 0
    elif args.command == 'list':
        cow = cow_backend()
        for record in git('worktree', 'list', '--porcelain').split('\n\n'):
            fields = record.splitlines(); path = Path(fields[0][9:]); wt = path.name
            branch = next((x[7:].removeprefix('refs/heads/') for x in fields if x.startswith('branch ')), '(detached)')
            head = next((x[5:] for x in fields if x.startswith('HEAD ')), '?')
            try:
                dirty = bool(git('status', '--porcelain', cwd=path))
            except (subprocess.CalledProcessError, FileNotFoundError):
                dirty = 'unknown'
            # Actual backend, read from the build record; trees predating the COW backend
            # report `unknown` (read-only — the stock of existing worktrees is not migrated).
            backend, backend_reason = cow.backend_of(project, wt)
            directory = tmp / wt
            if directory.is_dir() and not directory.is_symlink():
                uncommitted, committed = audit(project, wt)
                counts = f'artifacts={uncommitted + committed} committed={committed} uncommitted={uncommitted}'
            else:
                counts = 'artifacts=0 committed=0 uncommitted=0'
            reason = f' backendReason={backend_reason}' if backend_reason else ''
            print(f'{wt} path={path} branch={branch} HEAD={head} dirty={dirty} backend={backend}{reason} {counts}')
    elif args.command == 'audit':
        dirs = [tmp / args.name] if args.name else sorted(tmp.iterdir()) if tmp.exists() else []
        for directory in dirs:
            if directory.name != 'worktree-audit' and directory.is_dir() and not directory.is_symlink():
                uncommitted, committed = audit(project, directory.name)
                print(f'{directory.name}: committed={committed} uncommitted={uncommitted}')
    else:
        if args.ttl_days < 0 or (args.apply and args.dry_run):
            raise ValueError('invalid TTL or conflicting apply/dry-run')
        candidates = []
        for directory in sorted(tmp.iterdir()) if tmp.exists() else []:
            if directory.name == 'worktree-audit' or directory.is_symlink() or not directory.is_dir():
                continue
            # Exclude only the generated root manifest, not artifacts of the same name.
            entries = [directory] + [p for p in directory.rglob('*') if p != directory / 'MANIFEST.md']
            if any(p.is_symlink() for p in entries):
                print(f'WARNING unsafe symlink: {directory}'); continue
            # Only artifact timestamps age a directory. The directory's OWN mtime
            # is not one: `audit` rewrites the generated MANIFEST.md on every run,
            # and that bumps the parent directory's mtime — counting it would let
            # the routine audit reset the TTL clock and the clean would never fire
            # (author ruling 2026-11-16/11-19: past the TTL it must really delete).
            stamps = [p.stat().st_mtime for p in entries if p != directory]
            latest = max(stamps) if stamps else directory.stat().st_mtime
            if time.time() - latest <= args.ttl_days * 86400:
                continue
            uncommitted, _ = audit(project, directory.name)
            if uncommitted and not args.force:
                print(f'WARNING retained {directory}: {uncommitted} uncommitted'); continue
            candidates.append(directory)
        for directory in candidates:
            print(f'{"DELETE" if args.apply else "DRY-RUN"} {directory}')
        print(f'{"cleaned" if args.apply else "would clean"} {len(candidates)} director(ies) past the {args.ttl_days}-day TTL'
              + ('' if args.apply else ' (dry-run: pass --apply to delete)'))
        if args.apply and candidates:
            audit_base = tmp / 'worktree-audit'
            if audit_base.is_symlink():
                raise ValueError(f'unsafe audit directory: {audit_base}')
            audit_base.mkdir(exist_ok=True)
            stamp = dt.datetime.now().strftime('%Y%m%d_%H%M%S_%f')
            audit_dir = audit_base / stamp
            audit_dir.mkdir()
            listing = '\n'.join(str(p) for p in candidates)
            for directory in candidates:
                report = audit_dir / f'clean-{directory.name}.txt'
                report.write_text(f'Candidates:\n{listing}\n\nManifest for {directory}:\n' + (directory / 'MANIFEST.md').read_text(encoding='utf-8'), encoding='utf-8')
                print(f'AUDIT {report}')
            for directory in candidates:
                shutil.rmtree(directory)
    return 0


if __name__ == '__main__':
    try:
        sys.exit(main())
    except (ValueError, OSError, subprocess.CalledProcessError) as exc:
        print(f'Error: {exc}', file=sys.stderr)
        sys.exit(2)
