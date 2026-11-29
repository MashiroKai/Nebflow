#!/usr/bin/env python3
"""standref 指针换装面测试（2026-11-30 切换封口批，#3475 续席；同日补强批
#3480 复验 F2/F3/F4 最低风险方案）。

覆盖：协议标记协商（无标记 = legacy 逐字节行为）、指针安装/替换/迁移/回滚、
悬空与坏指针显式拒载（绝不静默）、GC 退休降格（永不自动删除；退休台账时钟）
与显式 purge 维护路径、回滚逐候选校验（较新无效候选不阻塞更老有效备份）、
recover-legacy 受支持恢复（运行旧 jar 前的正式降级路径）、目录占用下换装仍成功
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
        # list/search 只认 --data-root；install/rollback/purge/recover-legacy 两者皆收。
        flag = '--root' if args and args[0] in ('install', 'rollback', 'purge', 'recover-legacy') else '--data-root'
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
        stamps = [p for p in (self.root / 'plugins-versions' / 'demo').iterdir() if p.is_dir()]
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
        self.assertIn('no valid rollback source', r.stderr)
        self.assertEqual(self.sidecar()['target'], before, '失败回滚不动指针')
        data = self.list_json()
        self.assertEqual(data['plugins'], [], '悬空指针不装载（显式拒载面）')
        self.assertIn('standref pointer dangling', data['rejected'][0]['reason'])

    def test_rollback_skips_invalid_newer_candidates(self):
        """#3480 F3：较新的无效候选（崩溃残骸/半删旧树）只跳过点名，绝不阻塞
        更老的有效备份；候选验证通过后才原子翻转。"""
        self.run_cli('install', self.pkg)          # v1
        build_pkg(self.base, version='2')
        self.run_cli('install', self.pkg)          # v2
        build_pkg(self.base, version='3')
        self.run_cli('install', self.pkg)          # v3 = 当前
        vroot = self.root / 'plugins-versions' / 'demo'
        stamps = sorted(p.name for p in vroot.iterdir() if p.is_dir())
        v1_stamp, v2_stamp = stamps[0], stamps[1]
        # 崩溃残骸：最新位的半截树（叶目录只有半个 manifest）
        residue = vroot / '99991231235959999999-crash'
        (residue / 'demo').mkdir(parents=True)
        (residue / 'demo' / 'plugin.json').write_text('{ "name": "demo" ')  # 撕裂 JSON
        # 半删旧树：v2 的叶被拆掉 manifest
        (vroot / v2_stamp / 'demo' / 'plugin.json').unlink()
        r = self.run_cli('rollback', 'demo')
        self.assertEqual(r.returncode, 0, f'无效新候选不得阻塞回滚: {r.stderr}')
        self.assertEqual(json.loads(self.sidecar_leaf().joinpath('plugin.json').read_text())['version'], '1',
                         '回滚跳过残骸与半删树，落到最老的有效候选 v1')
        self.assertIn('candidate skipped (invalid, trying older)', r.stderr)
        self.assertIn('99991231235959999999-crash', r.stderr, '残骸按相对路径点名')
        self.assertIn(v2_stamp, r.stderr, '半删旧树按相对路径点名')
        self.assertEqual(self.list_json()['plugins'][0]['version'], '1')

    def test_rollback_all_invalid_is_explicit_and_pointer_untouched(self):
        self.run_cli('install', self.pkg)          # v1 = 唯一候选之外的当前
        build_pkg(self.base, version='2')
        self.run_cli('install', self.pkg)          # v2 = 当前
        before = self.sidecar()['target']
        vroot = self.root / 'plugins-versions' / 'demo'
        v1_stamp = sorted(p.name for p in vroot.iterdir() if p.is_dir())[0]
        (vroot / v1_stamp / 'demo' / 'plugin.json').unlink()  # 唯一非当前候选拆坏
        r = self.run_cli('rollback', 'demo')
        self.assertNotEqual(r.returncode, 0, '全候选无效 = 显式拒绝，绝不翻到坏树上')
        self.assertIn('no valid rollback source', r.stderr)
        self.assertIn('candidate skipped (invalid, trying older)', r.stderr)
        self.assertEqual(self.sidecar()['target'], before, '指针保持原值完整')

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
        stamps = [p for p in (self.root / 'plugins-versions' / 'demo').iterdir() if p.is_dir()]
        self.assertEqual(len(stamps), 5, '宽限期内（全树新于 grace）GC 不降格任何版本树')
        leaf = self.sidecar_leaf()
        self.assertTrue((leaf / 'plugin.json').is_file(), '当前目标永不被 GC')

    def test_gc_demotes_beyond_keep_never_deletes(self):
        """补强批核心语义（#3480 F2）：超出 keep-3 且超过退休时钟的树只改名降格，
        文件原样在册（永不自动删除）；降格名退出解析面；当前目标不动。"""
        mod = load_cli_module()
        for v in ('1', '2', '3', '4', '5'):
            build_pkg(self.base, version=v)
            self.run_cli('install', self.pkg)
        # 把最老两棵树的 stamp 名改成 1 小时前（模拟台账缺失存量按创建年龄判定）
        import datetime
        vroot = self.root / 'plugins-versions' / 'demo'
        stamps = sorted(p for p in vroot.iterdir() if p.is_dir())
        old_base = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=1)
        aged = []
        for target in stamps[:2]:
            new_name = old_base.strftime('%Y%m%d%H%M%S%f') + '-' + target.name.split('-', 1)[1]
            renamed = vroot / new_name
            target.rename(renamed)
            aged.append(renamed)
        protect = vroot / sorted(p.name for p in vroot.iterdir() if p.is_dir())[-1]
        mod.gc_versions(str(self.root), 'demo', keep=3, protect=str(protect))
        live = sorted(p.name for p in vroot.iterdir() if p.is_dir() and not p.name.startswith('.trash-'))
        trashed = sorted(p.name for p in vroot.iterdir() if p.name.startswith('.trash-'))
        self.assertEqual(len(live), 3, f'超出 keep 的树降格出解析面，live={live}')
        self.assertEqual(len(trashed), 2, f'降格 = 改名（.trash- 前缀），不是删除: {trashed}')
        for t in vroot.glob('.trash-*'):
            self.assertTrue((t / 'demo' / 'plugin.json').is_file(),
                            f'降格树 {t.name} 文件原样在册（永不自动删除）')
        self.assertTrue((protect / 'demo' / 'plugin.json').is_file(), '当前目标永不降格')
        trash_names = {p.name for p in vroot.iterdir() if p.name.startswith('.trash-')}
        for stamp_dir in mod.version_stamp_dirs(str(self.root), 'demo'):
            self.assertNotIn(os.path.basename(stamp_dir), trash_names,
                             '降格名必须退出 version_stamp_dirs（解析面）')
        ledger = json.loads((vroot / '.retired.jsonl').read_text(encoding='utf-8').splitlines()[-1])
        self.assertEqual(ledger['event'], 'trash', '降格动作落台账')

    def test_gc_ledger_clock_governs_demotion(self):
        """退休台账是降格资格的时钟：树很新但退休已超宽限 → 降格；树老但退休
        未超宽限 → 不降格（读者窗口从「停止作为指针目标」起算）。"""
        mod = load_cli_module()
        import datetime
        build_pkg(self.base, version='1')
        self.run_cli('install', self.pkg)
        build_pkg(self.base, version='2')
        self.run_cli('install', self.pkg)  # v1 在此翻转中退休（台账落笔）
        vroot = self.root / 'plugins-versions' / 'demo'
        stamps = sorted(p.name for p in vroot.iterdir() if p.is_dir())
        v1_stamp, v2_stamp = stamps[0], stamps[1]
        # 只把 v1 的台账退休时刻拨到 1 小时前（创建时刻保持新鲜）
        ledger_path = vroot / '.retired.jsonl'
        lines = []
        for line in ledger_path.read_text(encoding='utf-8').splitlines():
            entry = json.loads(line)
            if entry['event'] == 'retire' and v1_stamp in entry['stamp']:
                entry['epoch'] = time.time() - 3600
            lines.append(json.dumps(entry, ensure_ascii=False, sort_keys=True))
        ledger_path.write_text('\n'.join(lines) + '\n', encoding='utf-8')
        mod.gc_versions(str(self.root), 'demo', keep=1, protect=str(vroot / v2_stamp))
        live = {p.name for p in vroot.iterdir() if p.is_dir() and not p.name.startswith('.trash-')}
        self.assertIn(v2_stamp, live, '当前目标永不降格')
        self.assertNotIn(v1_stamp, live, '退休时钟超宽限 ⇒ 降格（即使创建时刻很新）')
        self.assertTrue(any(n.startswith('.trash-') for n in {p.name for p in vroot.iterdir()}),
                        '降格而非删除')
        # 反向：退休时刻拨回新鲜（台账指向改名后的路径），创建时刻拨老 → 仍不降格
        trash = next(p for p in vroot.iterdir() if p.name.startswith('.trash-'))
        trash.rename(vroot / v1_stamp)  # 还原名，准备反向用例
        old = (datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=1)
               ).strftime('%Y%m%d%H%M%S%f')
        aged = vroot / (old + '-' + v1_stamp.split('-', 1)[1])
        (vroot / v1_stamp).rename(aged)
        led = []
        for line in (vroot / '.retired.jsonl').read_text(encoding='utf-8').splitlines():
            entry = json.loads(line)
            if entry['event'] in ('retire', 'trash') and v1_stamp in entry.get('stamp', ''):
                entry['event'] = 'trash'
                entry['stamp'] = f'plugins-versions/demo/{aged.name}'
                entry['epoch'] = time.time() - 1  # 刚退休 = 退休时钟新鲜
            led.append(json.dumps(entry, ensure_ascii=False, sort_keys=True))
        (vroot / '.retired.jsonl').write_text('\n'.join(led) + '\n', encoding='utf-8')
        mod.gc_versions(str(self.root), 'demo', keep=1, protect=str(vroot / v2_stamp))
        live = {p.name for p in vroot.iterdir() if p.is_dir() and not p.name.startswith('.trash-')}
        self.assertIn(aged.name, live, '退休时钟未超宽限 ⇒ 不降格（即使创建时刻很老）')

    def test_audit_records_pointer_mode(self):
        self.run_cli('install', self.pkg)
        audit = self.root / 'plugins-backups' / '.install-audit.jsonl'
        self.assertTrue(audit.is_file(), '真写入落审计（含指针模式）')
        entries = [json.loads(line) for line in audit.read_text(encoding='utf-8').splitlines()]
        self.assertEqual(len(entries), 1)
        self.assertEqual(entries[0]['outcome'], 'ok')
        self.assertIn('standref-pointer', entries[0]['mode'])

    # ── 补强批：显式 purge 维护路径（唯一删除入口） ────────────────────────────

    def _make_two_demoted_trees(self):
        """装 5 版 → 最老两棵按创建年龄拨老 → GC 降格（台账缺失存量走创建年龄分支）。"""
        mod = load_cli_module()
        import datetime
        for v in ('1', '2', '3', '4', '5'):
            build_pkg(self.base, version=v)
            self.run_cli('install', self.pkg)
        vroot = self.root / 'plugins-versions' / 'demo'
        stamps = sorted(p for p in vroot.iterdir() if p.is_dir())
        old_base = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=1)
        for target in stamps[:2]:
            new_name = old_base.strftime('%Y%m%d%H%M%S%f') + '-' + target.name.split('-', 1)[1]
            target.rename(vroot / new_name)
        protect = vroot / sorted(p.name for p in vroot.iterdir() if p.is_dir())[-1]
        mod.gc_versions(str(self.root), 'demo', keep=3, protect=str(protect))
        return mod, vroot

    def test_purge_removes_only_demoted_trees(self):
        self._make_two_demoted_trees()
        vroot = self.root / 'plugins-versions' / 'demo'
        live_before = sorted(p.name for p in vroot.iterdir() if p.is_dir() and not p.name.startswith('.trash-'))
        r = self.run_cli('purge', 'demo')
        self.assertEqual(r.returncode, 0, r.stderr)
        trashed = sorted(p.name for p in vroot.iterdir() if p.name.startswith('.trash-'))
        self.assertEqual(trashed, [], '降格树经显式 purge 后删除')
        live_after = sorted(p.name for p in vroot.iterdir() if p.is_dir() and not p.name.startswith('.trash-'))
        self.assertEqual(live_after, live_before, '未降格的树 purge 绝不碰')
        self.assertTrue((self.sidecar_leaf() / 'plugin.json').is_file(), '当前目标原样')
        self.assertIn('2 tree(s) removed', r.stdout)
        audit = [json.loads(line) for line in
                 (self.root / 'plugins-backups' / '.install-audit.jsonl').read_text(encoding='utf-8').splitlines()]
        self.assertEqual(audit[-1]['cmd'], 'purge', '维护删除落审计')
        self.assertEqual(audit[-1]['outcome'], 'ok')
        r2 = self.run_cli('purge', 'demo')
        self.assertEqual(r2.returncode, 0, r2.stderr)
        self.assertIn('nothing to purge', r2.stdout, '幂等：无降格树 = 空操作成功')

    def test_purge_dry_run_writes_nothing(self):
        self._make_two_demoted_trees()
        vroot = self.root / 'plugins-versions' / 'demo'
        before = sorted(p.name for p in vroot.iterdir())
        r = self.run_cli('purge', 'demo', '--dry-run')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('would purge', r.stdout)
        self.assertEqual(sorted(p.name for p in vroot.iterdir()), before, 'dry-run 零写入')

    def test_purge_refuses_unsafe_name(self):
        r = self.run_cli('purge', '../escape')
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('unsafe plugin name', r.stderr)

    # ── 补强批：recover-legacy 受支持恢复（运行旧 jar 前的正式降级路径） ──────

    def test_recover_legacy_restores_premigration_backup(self):
        # legacy v1 → 引擎升级（标记出现）→ 指针化迁移到 v2
        (self.root / '.stand-plugins-protocol.json').unlink()
        self.run_cli('install', self.pkg)
        (self.root / '.stand-plugins-protocol.json').write_text(json.dumps(MARKER))
        build_pkg(self.base, version='2')
        self.run_cli('install', self.pkg)
        self.assertFalse((self.root / 'plugins' / 'demo').exists(), '迁移把真目录挪去备份区')
        r = self.run_cli('recover-legacy', 'demo')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('migration-backup', r.stdout, '恢复源 = 迁移备份')
        self.assertIn('downgrade contract', r.stdout, '降级契约随恢复输出')
        real = self.root / 'plugins' / 'demo'
        self.assertEqual(json.loads((real / 'plugin.json').read_text())['version'], '1',
                         '真目录还原为 pre-指针版本')
        self.assertFalse((self.root / 'plugins' / 'demo.standref').exists(), 'sidecar 移除')
        data = self.list_json()
        self.assertEqual([p['version'] for p in data['plugins']], ['1'])
        self.assertFalse(data['plugins'][0].get('standref'), 'list 回 legacy 形态')
        # 旧/新版完整保留：恢复前后版本树集合与备份集零变化（首次迁移两侧可见性原样）
        vroot = self.root / 'plugins-versions' / 'demo'
        trees_before = sorted(p.name for p in vroot.iterdir())
        backups_before = sorted(p.name for p in (self.root / 'plugins-backups').iterdir())
        r2 = self.run_cli('recover-legacy', 'demo')  # 幂等重跑
        self.assertEqual(r2.returncode, 0, r2.stderr)
        self.assertEqual(sorted(p.name for p in vroot.iterdir()), trees_before, '版本树零变化')
        self.assertEqual(sorted(p.name for p in (self.root / 'plugins-backups').iterdir()),
                         backups_before, '备份/残骸证据零变化')
        self.assertEqual(json.loads((self.root / 'plugins' / 'demo' / 'plugin.json').read_text())['version'], '1')

    def test_recover_legacy_remnant_unlinks_sidecar_only(self):
        # 占用残骸形态：真目录 v1 留在原地（挪不动），sidecar 手工指向 v2 版本树
        (self.root / '.stand-plugins-protocol.json').unlink()
        self.run_cli('install', self.pkg)  # legacy v1 真目录
        (self.root / '.stand-plugins-protocol.json').write_text(json.dumps(MARKER))
        pkg2 = build_pkg(self.base / 'v2pkg', version='2')
        shutil.copytree(str(pkg2), str(self.root / 'plugins-versions' / 'demo' / 's2' / 'demo'),
                        symlinks=True)
        (self.root / 'plugins').mkdir(exist_ok=True)
        (self.root / 'plugins' / 'demo.standref').write_text(json.dumps(
            {'v': 1, 'target': 'plugins-versions/demo/s2/demo', 'version': '2', 'at': 'x'}),
            encoding='utf-8')
        real_manifest = self.root / 'plugins' / 'demo' / 'plugin.json'
        before_bytes = real_manifest.read_bytes()
        r = self.run_cli('recover-legacy', 'demo')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('real-dir-remnant', r.stdout, '残骸真目录本身就是恢复源')
        self.assertEqual(real_manifest.read_bytes(), before_bytes, '残骸零触碰（原地重新可见）')
        self.assertFalse((self.root / 'plugins' / 'demo.standref').exists())
        data = self.list_json()
        self.assertEqual([p['version'] for p in data['plugins']], ['1'], '去影没 = 旧版本回到两视图')

    def test_recover_legacy_materializes_pointer_target(self):
        self.run_cli('install', self.pkg)  # 新装指针 v1：无真目录、无迁移备份
        r = self.run_cli('recover-legacy', 'demo')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('pointer-target', r.stdout, '无备份时物化指针目标内容')
        self.assertEqual(json.loads((self.root / 'plugins' / 'demo' / 'plugin.json').read_text())['version'], '1')
        self.assertFalse((self.root / 'plugins' / 'demo.standref').exists())
        self.assertEqual(self.list_json()['plugins'][0]['version'], '1')

    def test_recover_legacy_idempotent_and_absent_explicit(self):
        self.run_cli('install', self.pkg)
        r = self.run_cli('recover-legacy', 'demo')  # 第一次：物化
        self.assertEqual(r.returncode, 0, r.stderr)
        r2 = self.run_cli('recover-legacy', 'demo')  # 第二次：已 legacy = 幂等空操作
        self.assertEqual(r2.returncode, 0, r2.stderr)
        self.assertIn('already legacy', r2.stdout)
        shutil.rmtree(self.root / 'plugins' / 'demo')
        r3 = self.run_cli('recover-legacy', 'demo')  # 双缺席 = 显式报错
        self.assertNotEqual(r3.returncode, 0)
        self.assertIn('nothing to recover', r3.stderr)

    def test_recover_legacy_dry_run_writes_nothing(self):
        self.run_cli('install', self.pkg)
        r = self.run_cli('recover-legacy', 'demo', '--dry-run')
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertIn('dry-run: recover-legacy demo', r.stdout)
        self.assertTrue((self.root / 'plugins' / 'demo.standref').is_file(), 'dry-run 不动 sidecar')
        self.assertFalse((self.root / 'plugins' / 'demo').exists(), 'dry-run 不物化真目录')

    def test_recover_legacy_no_source_is_explicit(self):
        # 悬空指针 + 无备份 + 无真目录：预检失败先于任何可见变化
        self.run_cli('install', self.pkg)
        shutil.rmtree(self.root / 'plugins-versions')
        r = self.run_cli('recover-legacy', 'demo')
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('no valid recovery source', r.stderr)
        self.assertTrue((self.root / 'plugins' / 'demo.standref').is_file(), '拒绝不动指针')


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


@unittest.skipUnless(sys.platform == 'win32', 'Windows 开句柄占用语义（进程 cwd 锁目录改名）')
class PurgeOccupationTest(unittest.TestCase):
    """降格树被占用（进程 cwd 在其内锁改名）时 purge 跳过该树、绝不部分删除；
    其余降格树照常清理。自动 GC 对同一占用形态 = 改名失败本轮跳过（降格而非
    删除 ⇒ 占用在自动路径上同样无害）。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.root = self.base / 'root'
        self.root.mkdir()
        (self.root / '.stand-plugins-protocol.json').write_text(json.dumps(MARKER))
        self.pkg = build_pkg(self.base)

    def run_cli(self, *args):
        flag = '--root' if args and args[0] in ('install', 'rollback', 'purge', 'recover-legacy') else '--data-root'
        return subprocess.run([sys.executable, str(CLI), *map(str, args), flag, str(self.root)],
                              capture_output=True, text=True, timeout=120)

    def test_occupied_demoted_tree_skipped_not_partially_deleted(self):
        mod = load_cli_module()
        import datetime
        for v in ('1', '2', '3', '4', '5'):
            build_pkg(self.base, version=v)
            self.run_cli('install', self.pkg)
        vroot = self.root / 'plugins-versions' / 'demo'
        stamps = sorted(p for p in vroot.iterdir() if p.is_dir())
        old_base = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=1)
        for target in stamps[:2]:
            new_name = old_base.strftime('%Y%m%d%H%M%S%f') + '-' + target.name.split('-', 1)[1]
            target.rename(vroot / new_name)
        protect = vroot / sorted(p.name for p in vroot.iterdir() if p.is_dir())[-1]
        mod.gc_versions(str(self.root), 'demo', keep=3, protect=str(protect))
        trashed = sorted(p for p in vroot.iterdir() if p.name.startswith('.trash-'))
        self.assertEqual(len(trashed), 2)
        occupied, free = trashed[0], trashed[1]
        holder_code = (
            "import os, time\n"
            f"os.chdir({str(occupied)!r})\n"
            "time.sleep(8)\n"
        )
        holder = subprocess.Popen([sys.executable, '-c', holder_code])
        try:
            time.sleep(1.5)  # 等 holder 落座 cwd
            r = self.run_cli('purge', 'demo')
            self.assertEqual(r.returncode, 0, f'占用树跳过不失败: {r.stderr}')
            self.assertIn('occupied or unrenamable', r.stderr, '占用树本轮跳过并点名')
            self.assertTrue((occupied / 'demo' / 'plugin.json').is_file(),
                            '被占用降格树完整在册（绝不部分删除）')
            self.assertFalse(free.exists(), '未被占用的降格树照常清理')
        finally:
            holder.kill()
            holder.wait()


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
