import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts' / 'check-doc-figures.py'

spec = importlib.util.spec_from_file_location('check_doc_figures', SCRIPT)
assert spec is not None and spec.loader is not None
mod = importlib.util.module_from_spec(spec)
sys.modules[spec.name] = mod
spec.loader.exec_module(mod)


class CheckDocFiguresTest(unittest.TestCase):
    def test_valid_inline_relative_figures_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc_dir = Path(tmp) / 'doc'
            figs_dir = doc_dir / 'figs'
            figs_dir.mkdir(parents=True)
            (figs_dir / 'arch.png').write_bytes(b'PNG')
            (doc_dir / 'flow.svg').write_text('<svg/>', encoding='utf-8')
            md = doc_dir / 'report.md'
            md.write_text(
                '\n'.join([
                    '# Architecture Report',
                    '',
                    '## Overview',
                    '![Architecture](figs/arch.png)',
                    '![Flow](flow.svg)',
                ] + ['line'] * 30),
                encoding='utf-8',
            )
            issues = mod.check_document(md)
            self.assertEqual(issues, [])
            self.assertEqual(mod.main([str(doc_dir)]), 0)

    def test_negative_missing_inline_figures_when_substantive(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc_dir = Path(tmp) / 'doc'
            doc_dir.mkdir(parents=True)
            md = doc_dir / 'design.md'
            md.write_text(
                '\n'.join([
                    '# 系统架构对比',
                    '',
                    '| 方案 | 延迟 |',
                    '|---|---|',
                    '| A | 10ms |',
                ] + ['说明正文'] * 30),
                encoding='utf-8',
            )
            issues = mod.check_document(md)
            self.assertEqual(len(issues), 1)
            self.assertEqual(issues[0].rule, 'missing-inline-figures')
            self.assertEqual(mod.main([str(doc_dir)]), 1)

    def test_negative_missing_inline_figures_when_sibling_images_exist(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc_dir = Path(tmp) / 'doc'
            doc_dir.mkdir(parents=True)
            (doc_dir / 'shot.png').write_bytes(b'PNG')
            md = doc_dir / 'notes.md'
            md.write_text('# Short Note\n\nNo figures embedded.\n', encoding='utf-8')
            issues = mod.check_document(md)
            self.assertEqual(len(issues), 1)
            self.assertEqual(issues[0].rule, 'missing-inline-figures')
            self.assertIn('sibling image', issues[0].message)

    def test_negative_absolute_image_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc_dir = Path(tmp) / 'doc'
            doc_dir.mkdir(parents=True)
            md = doc_dir / 'abs.md'
            md.write_text(
                '\n'.join([
                    '# Bad Paths',
                    '![Home](~/.stand/plots/a.png)',
                    '![Win](D:/stand-tmp/b.png)',
                    '![Uri](file:///C:/tmp/c.png)',
                    '<img src="/abs/d.png" />',
                ]),
                encoding='utf-8',
            )
            issues = mod.check_document(md)
            self.assertEqual(len(issues), 4)
            self.assertTrue(all(i.rule == 'absolute-image-path' for i in issues))

    def test_negative_outside_doc_dir(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            doc_dir = base / 'sub'
            doc_dir.mkdir(parents=True)
            (base / 'outside.png').write_bytes(b'PNG')
            md = doc_dir / 'escape.md'
            md.write_text('# Escape\n\n![Out](../outside.png)\n', encoding='utf-8')
            issues = mod.check_document(md)
            self.assertEqual(len(issues), 1)
            self.assertEqual(issues[0].rule, 'image-outside-doc-dir')

    def test_negative_broken_image_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc_dir = Path(tmp) / 'doc'
            doc_dir.mkdir(parents=True)
            md = doc_dir / 'broken.md'
            md.write_text('# Broken\n\n![Missing](figs/missing.png)\n', encoding='utf-8')
            issues = mod.check_document(md)
            self.assertEqual(len(issues), 1)
            self.assertEqual(issues[0].rule, 'broken-image-link')

    def test_code_fence_image_syntax_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            doc_dir = Path(tmp) / 'doc'
            doc_dir.mkdir(parents=True)
            md = doc_dir / 'short.md'
            md.write_text(
                '# Short Guide\n\n```markdown\n![Example](~/ignored.png)\n```\n',
                encoding='utf-8',
            )
            issues = mod.check_document(md)
            self.assertEqual(issues, [])


if __name__ == '__main__':
    unittest.main()
