import json
import tempfile
import unittest
from pathlib import Path

from importlib.util import spec_from_file_location, module_from_spec

MODULE = Path(__file__).resolve().parents[1] / 'branch-policy.py'
spec = spec_from_file_location('branch_policy', MODULE)
policy = module_from_spec(spec)
spec.loader.exec_module(policy)


class BranchPolicySpec(unittest.TestCase):
    def test_missing_file_defaults_to_creation_base_and_true(self):
        with tempfile.TemporaryDirectory() as td:
            got = policy.resolve_policy(td, 'feat/base')
            self.assertTrue(got['mergeOnComplete'])
            self.assertEqual(got['integrationLine'], 'feat/base')
            self.assertEqual(got['source'], 'default')

    def test_missing_or_unusable_base_falls_back_to_main(self):
        with tempfile.TemporaryDirectory() as td:
            self.assertEqual(policy.resolve_policy(td)['integrationLine'], 'main')
            self.assertEqual(policy.resolve_policy(td)['protectedTargets'], [])

    def test_project_policy_wins(self):
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / '.nebflow' / 'branch-policy.json'
            path.parent.mkdir()
            path.write_text(json.dumps({'version': 1, 'integrationLine': 'feat/base', 'mergeOnComplete': True, 'protectedTargets': ['main', 'release*'], 'protectedPush': ['*']}))
            self.assertEqual(policy.resolve_policy(td, 'main')['source'], 'project')

    def test_invalid_boolean_and_missing_line_rejected(self):
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / '.nebflow' / 'branch-policy.json'
            path.parent.mkdir()
            path.write_text(json.dumps({'version': 1, 'integrationLine': 'feat/base', 'mergeOnComplete': 'yes', 'protectedTargets': [], 'protectedPush': []}))
            with self.assertRaisesRegex(ValueError, 'boolean'):
                policy.resolve_policy(td)


if __name__ == '__main__':
    unittest.main()
