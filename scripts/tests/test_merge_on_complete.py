import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1] / 'merge-on-complete.py'
spec = importlib.util.spec_from_file_location('merge_complete', MODULE)
complete_module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(complete_module)


class CompletionHookSpec(unittest.TestCase):
    def test_requires_accepted_delivery(self):
        with tempfile.TemporaryDirectory() as td:
            with self.assertRaisesRegex(ValueError, 'accepted delivery'):
                complete_module.complete(td, 'missing', accepted=False)

    def test_declared_protection_blocks_stand_main_but_not_dostel_main(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            reg = root / '.stand' / 'registry' / 'x.json'
            reg.parent.mkdir(parents=True)
            reg.write_text(json.dumps({'base_ref': 'main', 'branch': 'bug/x', 'task_id': 'task-x'}))
            (root / '.nebflow').mkdir()
            policy = root / '.nebflow' / 'branch-policy.json'
            policy.write_text(json.dumps({'version': 1, 'integrationLine': 'main', 'mergeOnComplete': True, 'protectedTargets': ['main', 'release*'], 'protectedPush': ['*']}))
            result = complete_module.complete(root, 'x', accepted=True)
            self.assertEqual(result['status'], 'approval_required')
            self.assertEqual(result['target'], 'main')
            policy.write_text(json.dumps({'version': 1, 'integrationLine': 'main', 'mergeOnComplete': True, 'protectedTargets': ['release*'], 'protectedPush': ['*']}))
            self.assertFalse(complete_module._matches_protected('main', ['release*']))
            self.assertTrue(complete_module._matches_protected('release/beta', ['release*']))


if __name__ == '__main__':
    unittest.main()
