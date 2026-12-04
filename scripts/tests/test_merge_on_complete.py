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

    def test_protected_target_requests_approval_without_merge(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            reg = root / '.stand' / 'registry' / 'x.json'
            reg.parent.mkdir(parents=True)
            reg.write_text(json.dumps({'base_ref': 'main', 'branch': 'bug/x'}))
            (root / '.nebflow').mkdir()
            (root / '.nebflow' / 'branch-policy.json').write_text(json.dumps({'version': 1, 'integrationLine': 'main', 'mergeOnComplete': True, 'protectedTargets': ['main'], 'protectedPush': ['main']}))
            result = complete_module.complete(root, 'x', accepted=True)
            self.assertEqual(result['status'], 'approval_required')
            self.assertEqual(result['target'], 'main')


if __name__ == '__main__':
    unittest.main()
