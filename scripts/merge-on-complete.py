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


def _matches_protected(branch, patterns):
    return any(branch == pattern or (pattern.endswith('*') and branch.startswith(pattern[:-1])) for pattern in patterns)


def complete(project, worktree, accepted=False, gate_cmd=None, accepted_by='nebula', task_id=None):
    project = Path(project).resolve()
    if not accepted:
        raise ValueError('completion requires accepted delivery')
    registry = project / '.stand' / 'registry' / f'{worktree}.json'
    data = json.loads(registry.read_text(encoding='utf-8'))
    policy = branch_policy.resolve_policy(project, data.get('base_ref'))
    if accepted_by not in {'engine-auto', 'nebula', 'author'}:
        raise ValueError('acceptedBy must be engine-auto, nebula, or author')
    if not data.get('branch'):
        raise ValueError('task has no registered worktree branch')
    if not task_id and not data.get('task_id'):
        raise ValueError('task id is required; no unassociated worktree acceptance')
    if task_id and data.get('task_id') != task_id:
        raise ValueError('task id does not match registered worktree')
    target = data.get('merge_target') or policy['integrationLine']
    if _matches_protected(target, policy.get('protectedTargets', [])) and accepted_by != 'author':
        return {'status': 'approval_required', 'target': target}
    if not policy['mergeOnComplete'] and accepted_by == 'engine-auto':
        return {'status': 'merge_disabled', 'branch': data.get('branch')}
    cmd = [sys.executable, str(HERE / 'stand-wt.py'), '--root', str(project), 'land', worktree, '--target', target]
    gate_cmd = gate_cmd or policy.get('acceptCheck')
    if gate_cmd:
        cmd += ['--gate-cmd', gate_cmd]
    result = subprocess.run(cmd, cwd=project, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.returncode:
        text = result.stdout
        status = 'conflict_pending' if 'conflict' in text.lower() else 'new_red_blocked'
        if status == 'conflict_pending':
            listing = subprocess.run(['git', 'diff', '--name-only', '--diff-filter=U'], cwd=project, text=True, capture_output=True)
            return {'status': status, 'detail': text, 'conflictFiles': listing.stdout.splitlines()}
        return {'status': status, 'detail': text, 'testNames': [line for line in text.splitlines() if 'test' in line.lower()]}
    updated = json.loads(registry.read_text(encoding='utf-8'))
    merged = updated.get('merge_commit')
    event_path = project / '.stand' / 'registry' / 'delivery-events.jsonl'
    event = {
        'kind': 'delivery-accepted', 'taskId': task_id or data.get('task_id'), 'worktreeId': worktree,
        'project': project.name, 'sourceSha': data.get('merge_source_tip'), 'sourceBranch': data.get('branch'),
        'integrationLine': target, 'acceptedBy': accepted_by, 'policyVersion': policy.get('version'),
        'gateTier': policy.get('gateTier'), 'gateResult': 'passed' if gate_cmd else 'not-configured',
        'targetBaseSha': data.get('base_sha'), 'mergeSha': merged, 'status': 'merged',
    }
    with event_path.open('a', encoding='utf-8') as out:
        out.write(json.dumps(event, ensure_ascii=False) + '\n')
    return {'status': 'merged', 'target': target, 'mergeCommit': merged, 'detail': result.stdout, 'event': event}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--root', type=Path, required=True)
    parser.add_argument('--worktree', required=True)
    parser.add_argument('--accepted', action='store_true')
    parser.add_argument('--task')
    parser.add_argument('--accepted-by', choices=('engine-auto', 'nebula', 'author'), default='nebula')
    parser.add_argument('--gate-cmd')
    args = parser.parse_args()
    try:
        print(json.dumps(complete(args.root, args.worktree, args.accepted, args.gate_cmd, args.accepted_by, args.task), ensure_ascii=False))
    except (OSError, ValueError, json.JSONDecodeError) as exc:
        print(json.dumps({'status': 'rejected', 'detail': str(exc)}, ensure_ascii=False))
        return 2
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
