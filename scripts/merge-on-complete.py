#!/usr/bin/env python3
"""Explicit completion hook for policy-driven branch landing.

The caller must invoke this only after a batch delivery has been accepted. It does not
infer completion from a conversational turn and never pushes protected or remote refs.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import subprocess
import sys

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('branch_policy', HERE / 'branch-policy.py')
branch_policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(branch_policy)


def complete(project, worktree, accepted=False, gate_cmd=None):
    project = Path(project).resolve()
    if not accepted:
        raise ValueError('completion requires accepted delivery')
    registry = project / '.stand' / 'registry' / f'{worktree}.json'
    data = json.loads(registry.read_text(encoding='utf-8'))
    policy = branch_policy.resolve_policy(project, data.get('base_ref'))
    if not policy['mergeOnComplete']:
        return {'status': 'merge_disabled', 'branch': data.get('branch')}
    target = policy['integrationLine']
    if target in policy.get('protectedTargets', []):
        return {'status': 'approval_required', 'target': target}
    cmd = [sys.executable, str(HERE / 'stand-wt.py'), '--root', str(project), 'land', worktree, '--target', target]
    if gate_cmd:
        cmd += ['--gate-cmd', gate_cmd]
    result = subprocess.run(cmd, cwd=project, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.returncode:
        text = result.stdout
        status = 'conflict_pending' if 'conflict' in text.lower() else 'new_red_blocked'
        return {'status': status, 'detail': text}
    merged = json.loads(registry.read_text(encoding='utf-8')).get('merge_commit')
    return {'status': 'merged', 'target': target, 'mergeCommit': merged, 'detail': result.stdout}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--worktree', required=True)
    parser.add_argument('--accepted', action='store_true')
    parser.add_argument('--gate-cmd')
    args = parser.parse_args()
    try:
        print(json.dumps(complete(args.root, args.worktree, args.accepted, args.gate_cmd), ensure_ascii=False))
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        print(json.dumps({'status': 'rejected', 'detail': str(exc)}, ensure_ascii=False))
        return 2
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
