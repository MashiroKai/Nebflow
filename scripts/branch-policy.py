#!/usr/bin/env python3
"""Resolve project branch policy without silently weakening merge protections."""
import json
from pathlib import Path

POLICY = '.nebflow/branch-policy.json'


def resolve_policy(project, creation_base=None):
    """Read an explicit policy or apply safe defaults; invalid declarations fail closed."""
    project = Path(project)
    path = project / POLICY
    if not path.is_file():
        integration = creation_base or 'main'
        return {
            'version': 1,
            'developmentLine': None,
            'integrationLine': integration,
            'mergeOnComplete': True,
            'protectedTargets': ['main', 'release'],
            'protectedPush': ['main', 'release'],
            'gateTier': 'two-tier-format-affected-tests',
            'source': 'default',
        }
    data = json.loads(path.read_text(encoding='utf-8'))
    if data.get('version') != 1:
        raise ValueError('unsupported branch policy version')
    if type(data.get('mergeOnComplete')) is not bool:
        raise ValueError('mergeOnComplete must be boolean')
    integration = data.get('integrationLine')
    if not isinstance(integration, str) or not integration.strip():
        raise ValueError('integrationLine must be a non-empty branch name')
    for key in ('protectedTargets', 'protectedPush'):
        values = data.get(key)
        if not isinstance(values, list) or any(not isinstance(x, str) or not x for x in values):
            raise ValueError(f'{key} must be a list of branch names')
    if data.get('mergeOnComplete') and integration in data['protectedTargets']:
        raise ValueError(f'automatic merge target is protected: {integration}')
    return {**data, 'source': 'project'}
