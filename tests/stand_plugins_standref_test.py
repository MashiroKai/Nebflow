#!/usr/bin/env python3
"""standref 指针换装面测试（2026-11-30 切换封口批，#3475 续席）。

覆盖：协议标记协商（无标记 = legacy 逐字节行为）、指针安装/替换/迁移/回滚、
悬空与坏指针显式拒载（绝不静默）、GC 保留窗口与当前保护、目录占用下换装仍成功
（指针面不依赖 rename）、并发翻转读侧无撕裂（os.replace 原子性）。"""
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest

CLI = Path(__file__).resolve().parents[1] / 'tools' / 'stand-plugins'
SCHEMA = 'https://agent-plugins.org/schemas/1.0.0/plugin.schema.json'
MARKER = {"protocol": "stand-plugins/1", "standref": True}


def load_cli_module():
    loader = importlib.machinery.SourceFileLoader('stand_plugins_standref_mod', str(CLI))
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


class StandrefPointerTest(unittest.TestCase):
    """指针模式安装/替换/迁移/回滚与协商边界。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'root'
        self.root.mkdir()
        (self.root / '.stand-plugins-protocol.json').write_text(json.dumps(MARKER))
        self.pkg = build_pkg(self.base)

    def run_cli(self, *args):
        # list/search 只认 --data-root；install/rollback 两者皆收（main 里 root or data_root）。
        flag = '--root' if args and args[0] in ('install', 'rollback') else '--data-root'
        return subprocess.run([sys.executable, str(CLI), *map(str, args), flag, str(self.root)],
                              capture_output=True, text=True, timeout=120)

    def list_json(self):
        r = self.run_cli('list', '--json')
        self.assertEqual(r.returncode, 0, r.stderr)
        return json.loads(r.stdout)

    def sidecar(self):
        return json.loads((self.root / 'plugins' / 'demo.standref').read_text(encoding='utf-8'))

    def sidecar_leaf(self):
        rel = self.sidecar()['target']
        return self.root / Path(*rel.replace('\\', '/').split('/'))

    def test_no_marker_falls_back_to_legacy(self):
        (self.root / '.stand-plugins-protocol.json').unlink()
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertTrue((self.root / 'plugins' / 'demo' / 'plugin.json').is_file(),
                        '无标记 = legacy 真目录路径')
        self.assertFalse((self.root / 'plugins' / 'demo.standref').exists())
        self.assertFalse((self.root / 'plugins-versions').exists())

    def test_pointer_install_fresh_creates_version_tree_and_sidecar(self):
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('standref-pointer', r.stdout)
        leaf = self.sidecar_leaf()
        self.assertTrue((leaf / 'plugin.json').is_file(), '指针目标 = 完整版本树')
        self.assertFalse((self.root / 'plugins' / 'demo').exists(),
                         '新装路径从不创建真目录，也就没有 rename 缺席窗')
        data = self.list_json()
        self.assertEqual([p['name'] for p in data['plugins']], ['demo'])
        self.assertEqual(data['plugins'][0]['version'], '1')
        self.assertTrue(data['plugins'][0].get('standref'))
        self.assertEqual(data['rejected'], [])

    def test_pointer_replace_flips_sidecar_keeps_versions(self):
        self.run_cli('install', self.pkg)
        build_pkg(self.base, version='2')
        r = self.run_cli('install', self.pkg)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(json.loads(self.sidecar_leaf().joinpath('plugin.json').read_text())['version'], '2')
        stamps = list((self.root / 'plugins-versions' / 'demo').iterdir())
        self.assertEqual(len(stamps), 2, '两个版本树都保留（回滚面）')
        self.assertEqual(self.list_json()['plugins'][0]['version'], '2')

    def test_pointer_migration_from_real_dir(self):
        (self.root / '.stand-plugins-protocol.json').unlink()
        r = self.run_cli('install', self.pkg)  # legacy 先装 v1（真目录）
        self.assertEqual(r.returncode, 0, r.stderr)
        (self.root / '.stand-plugins-protocol.json').write_text(json.dumps(MARKER))
        build_pkg(self.base, version='2')
        r = self.run_cli('install', self.pkg)  # 引擎升级后指针化迁移
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(self.list_json()['plugins'][0]['version'], '2')
        backups = list((self.root / 'plugins-backups').glob('.backup-demo-*'))
        self.assertEqual(len(backups), 1, '迁移先留 legacy 备份证据再翻转')
        self.assertEqual(json.loads(backups[0].joinpath('plugin.json').read_text())['version'], '1')

    def test_pointer_rollback_to_previous_version(self):
        self.run_cli('install', self.pkg)
        build_pkg(self.base, version='2')
        self.run_cli('install', self.pkg)
        r = self.run_cli('rollback', 'demo')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('standref-pointer', r.stdout)
        self.assertEqual(json.loads(self.sidecar_leaf().joinpath('plugin.json').read_text())['version'], '1')
        self.assertEqual(self.list_json()['plugins'][0]['version'], '1')

    def test_pointer_rollback_falls_back_to_legacy_backup(self):
        (self.root / '.stand-plugins-protocol.json').unlink()
        self.run_cli('install', self.pkg)  # legacy v1
        (self.root / '.stand-plugins-protocol.json').write_text(json.dumps(MARKER))
        build_pkg(self.base, version='2')
        self.run_cli('install', self.pkg)  # 迁移到指针 v2；版本树只有 v2
        r = self.run_cli('rollback', 'demo')  # 无上一版本 → 回落到迁移备份（v1）
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(json.loads(self.sidecar_leaf().joinpath('plugin.json').read_text())['version'], '1')

    def test_pointer_rollback_without_any_source_is_explicit(self):
        self.run_cli('install', self.pkg)
        before = self.sidecar()['target']
        shutil.rmtree(self.root / 'plugins-versions')
        r = self.run_cli('rollback', 'demo')
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('no previous version or backup', r.stderr)
        self.assertEqual(self.sidecar()['target'], before, '失败回滚不动指针')
        data = self.list_json()
        self.assertEqual(data['plugins'], [], '悬空指针不装载（显式拒载面）')
        self.assertIn('standref pointer dangling', data['rejected'][0]['reason'])

    def test_dangling_pointer_is_explicit_rejection_not_silent_absence(self):
        self.run_cli('install', self.pkg)
        shutil.rmtree(self.root / 'plugins-versions')
        data = self.list_json()
        self.assertEqual(data['plugins'], [], '悬空指针不装载')
        self.assertEqual(len(data['rejected']), 1)
        self.assertEqual(data['rejected'][0]['name'], 'demo')
        self.assertIn('standref pointer dangling', data['rejected'][0]['reason'])

    def test_stem_identity_mismatch_is_explicit_rejection(self):
        pkg2 = self.base / 'package2'
        (pkg2 / 'skills' / 'x').mkdir(parents=True)
        (pkg2 / 'plugin.json').write_text(json.dumps(
            {'$schema': SCHEMA, 'name': 'other', 'version': '1', 'description': 'mismatch'}))
        (pkg2 / 'skills' / 'x' / 'SKILL.md').write_text('---\nname: x\ndescription: x\n---\n# X\n')
        shutil.copytree(str(pkg2), str(self.root / 'plugins-versions' / 'demo' / 's1' / 'other'),
                        symlinks=True)
        (self.root / 'plugins').mkdir()
        (self.root / 'plugins' / 'demo.standref').write_text(json.dumps(
            {'v': 1, 'target': 'plugins-versions/demo/s1/other', 'version': '1', 'at': 'x'}),
            encoding='utf-8')
        data = self.list_json()
        self.assertEqual(data['plugins'], [])
        self.assertIn("does not match target manifest name", data['rejected'][0]['reason'])

    def test_gc_grace_keeps_fresh_trees(self):
        for v in ('1', '2', '3', '4', '5'):
            build_pkg(self.base, version=v)
            r = self.run_cli('install', self.pkg)
            self.assertEqual(r.returncode, 0, r.stderr)
        stamps = sorted((self.root / 'plugins-versions' / 'demo').iterdir())
        self.assertEqual(len(stamps), 5, '宽限期内（全树新于 grace）GC 不删任何版本树')
        leaf = self.sidecar_leaf()
        self.assertTrue((leaf / 'plugin.json').is_file(), '当前目标永不被 GC')

    def test_gc_deletes_only_old_trees_beyond_keep(self):
        mod = load_cli_module()
        for v in ('1', '2', '3', '4', '5'):
            build_pkg(self.base, version=v)
            self.run_cli('install', self.pkg)
        # 把最老两棵树的 stamp 名改成 1 小时前（模拟年龄超过 grace），再跑 GC
        import datetime
        vroot = self.root / 'plugins-versions' / 'demo'
        stamps = sorted(vroot.iterdir())
        old_base = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=1)
        for target in stamps[:2]:
            new_name = old_base.strftime('%Y%m%d%H%M%S%f') + '-' + target.name.split('-', 1)[1]
            target.rename(vroot / new_name)
        protect = vroot / sorted(p.name for p in vroot.iterdir())[-1]
        mod.gc_versions(str(self.root), 'demo', keep=3, protect=str(protect))
        remaining = sorted(p.name for p in vroot.iterdir())
        self.assertEqual(len(remaining), 3, f'超出 keep-3 且超过宽限期的树被删，got {remaining}')
        self.assertTrue((protect / 'demo' / 'plugin.json').is_file(), '当前目标永不被 GC')

    def test_audit_records_pointer_mode(self):
        self.run_cli('install', self.pkg)
        audit = self.root / 'plugins-backups' / '.install-audit.jsonl'
        self.assertTrue(audit.is_file(), '真写入落审计（含指针模式）')
        entries = [json.loads(line) for line in audit.read_text(encoding='utf-8').splitlines()]
        self.assertEqual(len(entries), 1)
        self.assertEqual(entries[0]['outcome'], 'ok')
        self.assertIn('standref-pointer', entries[0]['mode'])


@unittest.skipUnless(sys.platform == 'win32', 'Windows 目录占用语义（进程 cwd 锁目录 rename）')
class OccupationImmunityTest(unittest.TestCase):
    """真目录被占用（进程 cwd 在其内锁 rename）时，指针换装仍成功——在位树从不
    rename。对照 legacy 路径的拒绝语义由既有 WindowsMutationTest 钉住。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'root'
        self.root.mkdir()
        self.pkg = build_pkg(self.base)

    def run_cli(self, *args):
        flag = '--root' if args and args[0] in ('install', 'rollback') else '--data-root'
        return subprocess.run([sys.executable, str(CLI), *map(str, args), flag, str(self.root)],
                              capture_output=True, text=True, timeout=120)

    def test_occupied_real_dir_does_not_block_pointer_install(self):
        r = self.run_cli('install', self.pkg)  # legacy 装 v1（无标记）
        self.assertEqual(r.returncode, 0, r.stderr)
        (self.root / '.stand-plugins-protocol.json').write_text(json.dumps(MARKER))
        build_pkg(self.base, version='2')
        dest_dir = self.root / 'plugins' / 'demo'
        holder_code = (
            "import os, time\n"
            f"os.chdir({str(dest_dir)!r})\n"
            "time.sleep(8)\n"
        )
        holder = subprocess.Popen([sys.executable, '-c', holder_code])
        try:
            time.sleep(1.5)  # 等 holder 落座 cwd
            r = self.run_cli('install', self.pkg)
            self.assertEqual(r.returncode, 0, f'占用不得阻塞指针换装: {r.stderr}')
            sidecar = json.loads((self.root / 'plugins' / 'demo.standref').read_text(encoding='utf-8'))
            leaf = self.root / Path(*sidecar['target'].replace('\\', '/').split('/'))
            self.assertEqual(json.loads(leaf.joinpath('plugin.json').read_text())['version'], '2')
        finally:
            holder.kill()
            holder.wait()
        # 真目录挪不动（占用）→ 留在原地；影没规则使其无害
        if (self.root / 'plugins' / 'demo').exists():
            listed = json.loads(self.run_cli('list', '--json').stdout)
            self.assertEqual([p['version'] for p in listed['plugins']], ['2'],
                             '真目录残骸必须被指针影没，list 只见新版本')


class AtomicFlipTest(unittest.TestCase):
    """并发翻转 × 读侧循环：指针文件从不撕裂、从不缺席，目标恒为完整版本树。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'root'
        self.root.mkdir()
        self.mod = load_cli_module()

    def test_flips_are_atomic_for_readers(self):
        versions = []
        (self.root / 'plugins').mkdir()
        for v in ('1', '2'):
            pkg = build_pkg(self.base, version=v)
            stamp = self.root / 'plugins-versions' / 'demo' / f'stamp-{v}' / 'demo'
            stamp.mkdir(parents=True)
            shutil.copytree(str(pkg), str(stamp), symlinks=True, dirs_exist_ok=True)
            versions.append((v, stamp))
        self.mod.write_sidecar_atomic(str(self.root), 'demo', 'plugins-versions/demo/stamp-1/demo', '1')
        errors = []
        done = []
        stop = threading.Event()

        def writer():
            i = 0
            while not stop.is_set() and i < 60:
                v, stamp = versions[i % 2]
                try:
                    self.mod.write_sidecar_atomic(str(self.root), 'demo',
                                                  f'plugins-versions/demo/stamp-{v}/demo', v)
                    done.append(v)
                except Exception as exc:  # pragma: no cover
                    errors.append(f'writer: {exc!r}')
                i += 1

        def reader():
            while not stop.is_set():
                # 读侧镜像引擎防御：IO 层瞬时失败（并发翻转的 NTFS 内核替换窗）有界
                # 重试后必须收敛——持续性缺席/撕裂/坏目标才计为违规（os.replace 原子
                # ⇒ 读者只见完整旧/新内容；JSONDecodeError 不重试 = 真撕裂必暴露）。
                deadline = time.time() + 1.0
                entry = None
                while True:
                    try:
                        with open(self.root / 'plugins' / 'demo.standref', encoding='utf-8') as f:
                            entry = json.load(f)
                        break
                    except (PermissionError, FileNotFoundError):
                        if time.time() > deadline:
                            errors.append('reader: persistent open failure (absence >1s)')
                            break
                        time.sleep(0.005)
                    except json.JSONDecodeError as exc:
                        errors.append(f'reader: torn JSON {exc}')
                        break
                if entry is None:
                    continue
                try:
                    target = self.root / Path(*entry['target'].replace('\\', '/').split('/'))
                    manifest = json.loads(target.joinpath('plugin.json').read_text(encoding='utf-8'))
                    if manifest['version'] not in ('1', '2'):
                        errors.append(f'reader: bad version {manifest}')
                except Exception as exc:
                    errors.append(f'reader: bad target {exc!r}')

        w = threading.Thread(target=writer)
        rs = [threading.Thread(target=reader) for _ in range(3)]
        for t in [w, *rs]:
            t.start()
        w.join()
        stop.set()
        for t in rs:
            t.join()
        self.assertEqual(errors, [], '翻转必须对读侧原子（无缺席、无撕裂、无坏目标、无翻转失败）')
        self.assertGreaterEqual(len(done), 30, '绝大多数翻转必须完成（有界重试只容忍极端瞬时占用）')


if __name__ == '__main__':
    unittest.main(verbosity=2)
