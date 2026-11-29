#!/usr/bin/env python3
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

CLI = Path(__file__).resolve().parents[1] / 'tools' / 'stand-plugins'
SCHEMA = 'https://agent-plugins.org/schemas/1.0.0/plugin.schema.json'

class InstallTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'root'
        self.pkg = self.base / 'package'
        (self.pkg / 'skills' / 'demo').mkdir(parents=True)
        (self.pkg / 'plugin.json').write_text(json.dumps({'$schema': SCHEMA, 'name': 'demo', 'version': '1', 'description': 'demo'}))
        (self.pkg / 'skills' / 'demo' / 'SKILL.md').write_text('---\nname: demo\ndescription: demo skill\n---\n# Demo\n')

    def run_cli(self, *args):
        return subprocess.run([sys.executable, str(CLI), *map(str, args), '--root', str(self.root)], capture_output=True, text=True)

    def test_nonexistent_environment_root_does_not_fall_back(self):
        home = self.base / 'home'
        (home / '.stand').mkdir(parents=True)
        env = {**os.environ, 'HOME': str(home), 'STAND_DATA_ROOT': str(self.root)}
        r = subprocess.run([sys.executable, str(CLI), 'install', str(self.pkg)], env=env, capture_output=True, text=True)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertTrue((self.root / 'plugins' / 'demo' / 'plugin.json').is_file())
        self.assertEqual(list((home / '.stand').iterdir()), [])

    def test_install_backup_and_rollback(self):
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        dest = self.root / 'plugins' / 'demo'
        old = (dest / 'plugin.json').read_bytes()
        manifest = json.loads(old); manifest['version'] = '2'
        (self.pkg / 'plugin.json').write_text(json.dumps(manifest))
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        backups = list((self.root / 'plugins-backups').glob('.backup-demo-*'))
        self.assertEqual(len(backups), 1)
        self.assertEqual((backups[0] / 'plugin.json').read_bytes(), old)
        r = self.run_cli('rollback', 'demo')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual((dest / 'plugin.json').read_bytes(), old)
        self.assertEqual(json.loads(backups[0].joinpath('plugin.json').read_text())['version'], '1')

    def test_invalid_lists_missing_and_writes_nothing(self):
        (self.pkg / 'plugin.json').unlink()
        (self.pkg / 'skills' / 'demo' / 'SKILL.md').write_text('bad')
        r = self.run_cli('install', self.pkg)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('plugin.json', r.stderr)
        self.assertIn('frontmatter', r.stderr)
        self.assertFalse(self.root.exists())

    def test_dry_run_no_writes(self):
        r = self.run_cli('install', self.pkg, '--dry-run')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('dry-run', r.stdout)
        self.assertFalse(self.root.exists())

    def test_reject_path_traversal_and_symlinks(self):
        m = json.loads((self.pkg / 'plugin.json').read_text()); m['name'] = '../escape'
        (self.pkg / 'plugin.json').write_text(json.dumps(m))
        self.assertNotEqual(self.run_cli('install', self.pkg).returncode, 0)
        m['name'] = 'demo'; (self.pkg / 'plugin.json').write_text(json.dumps(m))
        try:
            (self.pkg / 'link').symlink_to('/tmp')
        except OSError:
            self.skipTest('symlink creation not permitted on this platform (junction variant covers Windows)')
        self.assertNotEqual(self.run_cli('install', self.pkg).returncode, 0)
        self.assertFalse(self.root.exists())

# ── Windows 支持面（#3459 解除）：机制明示、写互斥、占用拒绝、有证恢复 ────────

EXPECTED_SWAP = ('exclusive-window rename dance' if sys.platform == 'win32'
                 else 'atomic directory exchange')


def load_cli_module():
    """按路径装载无扩展名的 tools/stand-plugins，供进程内单测打桩换树分支。"""
    loader = importlib.machinery.SourceFileLoader('stand_plugins_cli_mod', str(CLI))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


def build_pkg(base, version='1'):
    pkg = base / 'package'
    (pkg / 'skills' / 'demo').mkdir(parents=True, exist_ok=True)
    (pkg / 'plugin.json').write_text(json.dumps(
        {'$schema': SCHEMA, 'name': 'demo', 'version': version, 'description': 'demo'}))
    (pkg / 'skills' / 'demo' / 'SKILL.md').write_text(
        '---\nname: demo\ndescription: demo skill\n---\n# Demo\n')
    return pkg


class SwapMechanismTest(unittest.TestCase):
    """dry-run 与真实替换都必须点名机制：POSIX=原子交换；Windows=独占窗口两步。
    顺带钉审计面：真写入（成功）逐次落 plugins-backups/.install-audit.jsonl。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'root'
        self.pkg = build_pkg(self.base)

    def run_cli(self, *args):
        return subprocess.run([sys.executable, str(CLI), *map(str, args), '--root', str(self.root)],
                              capture_output=True, text=True, timeout=120)

    def audit_lines(self):
        audit = self.root / 'plugins-backups' / '.install-audit.jsonl'
        return [json.loads(line) for line in audit.read_text(encoding='utf-8').splitlines()]

    def test_dry_run_names_the_swap_mechanism_and_writes_nothing(self):
        r = self.run_cli('install', self.pkg, '--dry-run')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('dry-run', r.stdout)
        self.assertIn(EXPECTED_SWAP, r.stdout)
        self.assertFalse(self.root.exists())

    def test_upgrade_and_rollback_report_mechanism_and_audit(self):
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        old = (self.root / 'plugins' / 'demo' / 'plugin.json').read_bytes()
        build_pkg(self.base, version='2')
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn(EXPECTED_SWAP, r.stdout)
        self.assertIn('backup: ', r.stdout)
        self.assertEqual(json.loads((self.root / 'plugins' / 'demo' / 'plugin.json').read_text())['version'], '2')
        r = self.run_cli('rollback', 'demo')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual((self.root / 'plugins' / 'demo' / 'plugin.json').read_bytes(), old)
        entries = self.audit_lines()
        self.assertEqual([e['outcome'] for e in entries], ['ok', 'ok', 'ok'])
        self.assertEqual([e['cmd'] for e in entries], ['install', 'install', 'rollback'])
        self.assertEqual(entries[0]['mode'], 'rename into place (no existing destination)')
        self.assertIn(EXPECTED_SWAP, entries[1]['mode'])
        self.assertIn(EXPECTED_SWAP, entries[2]['mode'])
        self.assertTrue(entries[1]['backup'])


@unittest.skipUnless(sys.platform == 'win32', 'Windows 专属语义（msvcrt 写锁、句柄占用、junction）')
class WindowsMutationTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'root'
        self.pkg = build_pkg(self.base)

    def run_cli(self, *args):
        return subprocess.run([sys.executable, str(CLI), *map(str, args), '--root', str(self.root)],
                              capture_output=True, text=True, timeout=120)

    def audit_entries(self):
        audit = self.root / 'plugins-backups' / '.install-audit.jsonl'
        return [json.loads(line) for line in audit.read_text(encoding='utf-8').splitlines()]

    def test_open_handle_in_destination_refuses_before_any_visible_change(self):
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        v1 = (self.root / 'plugins' / 'demo' / 'skills' / 'demo' / 'SKILL.md').read_bytes()
        build_pkg(self.base, version='2')
        handle = open(self.root / 'plugins' / 'demo' / 'skills' / 'demo' / 'SKILL.md', 'rb')
        try:
            r = self.run_cli('install', self.pkg)
            self.assertNotEqual(r.returncode, 0)
            self.assertIn('refused before any visible change', r.stderr)
        finally:
            handle.close()
        self.assertEqual((self.root / 'plugins' / 'demo' / 'skills' / 'demo' / 'SKILL.md').read_bytes(),
                         v1, '被占用的目标必须原样保留（拒绝先于任何可见变化）')
        self.assertEqual(self.audit_entries()[-1]['outcome'], 'refused')

    def test_held_writer_lock_refuses_a_second_writer(self):
        import msvcrt
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        v1 = (self.root / 'plugins' / 'demo' / 'plugin.json').read_bytes()
        build_pkg(self.base, version='2')
        lock = open(self.root / '.stand-plugins.lock', 'a')
        try:
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
            r = self.run_cli('install', self.pkg)  # LK_LOCK 约 10s 重试后放弃 = 拒绝
            self.assertNotEqual(r.returncode, 0)
            self.assertIn('another writer holds the install lock', r.stderr)
        finally:
            lock.close()
        self.assertEqual((self.root / 'plugins' / 'demo' / 'plugin.json').read_bytes(), v1)
        self.assertEqual(self.audit_entries()[-1]['outcome'], 'refused')

    def test_junction_inside_package_is_rejected_before_any_write(self):
        outside = self.base / 'outside'
        outside.mkdir()
        link = self.pkg / 'skills' / 'demo' / 'junction'
        mk = subprocess.run(['cmd', '/c', 'mklink', '/J', str(link), str(outside)],
                            capture_output=True)  # 不解码：mklink 输出是 OEM 代码页
        self.assertEqual(mk.returncode, 0, repr(mk.stdout) + repr(mk.stderr))
        r = self.run_cli('install', self.pkg)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('junction', r.stderr)
        self.assertFalse(self.root.exists(), '预检拒绝不得创建数据根')


class RestoreEvidenceTest(unittest.TestCase):
    """进程内打桩 os.rename，钉死独占窗口的两条失败形态：
    第二步失败 → 旧树原位恢复；双重失败 → 旧树留证、目标缺席被点名。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        base = Path(self.tmp.name)
        self.stage = base / 'stage'
        self.stage.mkdir()
        self.staged = self.stage / 'demo'
        self.staged.mkdir()
        (self.staged / 'marker.txt').write_text('v2', encoding='utf-8')
        self.dest = base / 'plugins' / 'demo'
        self.dest.mkdir(parents=True)
        (self.dest / 'marker.txt').write_text('v1', encoding='utf-8')
        self.mod = load_cli_module()

    def run_replace(self, fail_second, fail_restore):
        real = os.rename
        calls = []

        def scripted(src, dst):
            calls.append((str(src), str(dst)))
            if len(calls) == 2 and fail_second:
                raise PermissionError(13, 'Access is denied')
            if len(calls) == 3 and fail_restore:
                raise PermissionError(13, 'Access is denied')
            return real(src, dst)

        with mock.patch.object(self.mod, 'ON_WINDOWS', True), \
                mock.patch('os.rename', side_effect=scripted):
            self.mod.replace_tree(str(self.staged), str(self.dest), str(self.stage), 'demo')
        return calls

    def test_second_rename_failure_restores_the_previous_tree(self):
        with self.assertRaises(OSError) as cm:
            self.run_replace(fail_second=True, fail_restore=False)
        self.assertIn('restored in place', str(cm.exception))
        self.assertEqual((self.dest / 'marker.txt').read_text(encoding='utf-8'), 'v1',
                         '恢复后目标必须是完整旧树')
        self.assertFalse((self.stage / '.replaced-demo').exists(), '旧树已归位，占位不得残留')

    def test_double_failure_preserves_previous_tree_as_evidence(self):
        with self.assertRaises(OSError) as cm:
            self.run_replace(fail_second=True, fail_restore=True)
        preserved = Path(cm.exception.preserve)
        self.assertTrue(preserved.is_dir(), '双重失败必须保住旧树')
        self.assertEqual(preserved.name, '.replaced-demo')
        self.assertEqual((preserved / 'marker.txt').read_text(encoding='utf-8'), 'v1')
        self.assertFalse(self.dest.exists())
        self.assertIn('preserved', str(cm.exception))
        self.assertIn('absent', str(cm.exception))


if __name__ == '__main__':
    unittest.main(verbosity=2)
