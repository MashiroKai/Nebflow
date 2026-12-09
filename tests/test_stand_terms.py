#!/usr/bin/env python3
"""Regression tests for tools/stand-terms CLI (--if-stale, stats staleness, list summary filter)."""

import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
STAND_TERMS = REPO_ROOT / "tools" / "stand-terms"
SCRIPTS_DIR = REPO_ROOT / "src" / "main" / "resources" / "seed" / "plugins" / "visual-report" / "skills" / "wiki-docs" / "scripts"


def run_cli(args, data_root):
    cmd = [sys.executable, str(STAND_TERMS), "--data-root", str(data_root)] + args
    return subprocess.run(cmd, capture_output=True, text=True)


class StandTermsCliTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.data_root = Path(self.tmp.name)
        proj = self.data_root / "projects" / "demo"
        (proj / ".stand" / "docs").mkdir(parents=True)
        (proj / "project.json").write_text('{"name":"demo"}', encoding="utf-8")
        self.vault = proj / ".stand" / "docs"
        (self.vault / "glossary.md").write_text(
            "---\ntype: glossary\nstatus: open\n---\n\n# Glossary\n\n- Alpha — first term #proj/demo #topic/test ^term-alpha\n",
            encoding="utf-8",
        )
        (self.vault / "note__20261209_120000.md").write_text(
            "---\ntype: note\nstatus: open\nsummary: 这是一份用于测试词条索引摘要过滤以及新鲜度检查逻辑的样本文档长度在四十到一百字之间。\n---\n\n# Sample Note\n\nBody.\n",
            encoding="utf-8",
        )

    def tearDown(self):
        self.tmp.cleanup()

    def test_if_stale_and_stats_and_list_summary_filter(self):
        # 1. Initial rebuild
        res = run_cli(["rebuild", "--scripts", str(SCRIPTS_DIR), "--json"], self.data_root)
        self.assertEqual(res.returncode, 0, res.stderr)
        data = json.loads(res.stdout)
        self.assertFalse(data.get("skipped", False))
        self.assertEqual(data["documents"], 2)

        # 2. stats reports fresh
        st = run_cli(["stats", "--json"], self.data_root)
        self.assertEqual(st.returncode, 0, st.stderr)
        st_data = json.loads(st.stdout)
        self.assertFalse(st_data["stale"])
        self.assertEqual(st_data["stale_count"], 0)

        # 3. rebuild --if-stale skips when fresh
        skip = run_cli(["rebuild", "--if-stale", "--scripts", str(SCRIPTS_DIR), "--json"], self.data_root)
        self.assertEqual(skip.returncode, 0, skip.stderr)
        skip_data = json.loads(skip.stdout)
        self.assertTrue(skip_data["skipped"])
        self.assertEqual(skip_data["reason"], "fresh")

        # 4. list excludes document_summary by default
        ls_default = run_cli(["list", "--json"], self.data_root)
        self.assertEqual(ls_default.returncode, 0, ls_default.stderr)
        ls_def_data = json.loads(ls_default.stdout)
        self.assertEqual(ls_def_data["count"], 1)
        self.assertEqual([r["source"] for r in ls_def_data["results"]], ["glossary"])

        # 5. list --include-summaries includes document_summary
        ls_inc = run_cli(["list", "--include-summaries", "--json"], self.data_root)
        self.assertEqual(ls_inc.returncode, 0, ls_inc.stderr)
        ls_inc_data = json.loads(ls_inc.stdout)
        self.assertEqual(ls_inc_data["count"], 2)
        self.assertIn("document_summary", {r["source"] for r in ls_inc_data["results"]})

        # 6. explicit --source document_summary still works
        ls_src = run_cli(["list", "--source", "document_summary", "--json"], self.data_root)
        self.assertEqual(ls_src.returncode, 0, ls_src.stderr)
        ls_src_data = json.loads(ls_src.stdout)
        self.assertEqual(ls_src_data["count"], 1)
        self.assertEqual(ls_src_data["results"][0]["source"], "document_summary")

        # 7. Modify vault -> stats detects stale, rebuild --if-stale rebuilds
        extra = self.vault / "extra__20261209_120100.md"
        extra.write_text("---\ntype: note\nstatus: open\n---\n\n# Extra\n", encoding="utf-8")
        st2 = run_cli(["stats", "--json"], self.data_root)
        st2_data = json.loads(st2.stdout)
        self.assertTrue(st2_data["stale"])
        self.assertEqual(st2_data["stale_count"], 1)

        rb2 = run_cli(["rebuild", "--if-stale", "--scripts", str(SCRIPTS_DIR), "--json"], self.data_root)
        self.assertEqual(rb2.returncode, 0, rb2.stderr)
        rb2_data = json.loads(rb2.stdout)
        self.assertFalse(rb2_data.get("skipped", False))
        self.assertEqual(rb2_data["documents"], 3)

    def test_search_and_adjacent_extraction_and_paren_normalization(self):
        (self.vault / "glossary.md").write_text(
            "---\ntype: glossary\nstatus: open\n---\n\n# Glossary\n\n"
            "- 设备迁移（Device Migration） — 跨设备无缝接管工作流。 #proj/demo #topic/mig ^device-mig\n"
            "- 锚点对齐 (Anchor Align) — 确保双端块锚一致。 #proj/demo #topic/align ^anchor-align\n",
            encoding="utf-8",
        )
        (self.vault / "terms__20261209_120500.md").write_text(
            "---\ntype: note\nstatus: open\n---\n\n# 词条包\n\n"
            "- 词条甲 — 第一条独立定义。 #proj/demo #topic/test ^term-one\n"
            "- 词条乙 — 第二条独立定义，含特殊关键词量子门。 #proj/demo #topic/test ^term-two\n",
            encoding="utf-8",
        )

        rb = run_cli(["rebuild", "--scripts", str(SCRIPTS_DIR), "--json"], self.data_root)
        self.assertEqual(rb.returncode, 0, rb.stderr)
        rb_data = json.loads(rb.stdout)
        # 2 glossary + 2 doc + 1 document_summary = 5
        self.assertEqual(rb_data["terms"], 5, rb_data)

        # show by normalized main name (full-width & half-width parens stripped)
        sh1 = run_cli(["show", "设备迁移", "--json"], self.data_root)
        self.assertEqual(sh1.returncode, 0, sh1.stderr)
        self.assertEqual(json.loads(sh1.stdout)["results"][0]["anchor"], "#^device-mig")

        # show by parenthetical alias (case-insensitive)
        sh2 = run_cli(["show", "anchor align", "--json"], self.data_root)
        self.assertEqual(sh2.returncode, 0, sh2.stderr)
        self.assertEqual(json.loads(sh2.stdout)["results"][0]["anchor"], "#^anchor-align")

        # search matches name, alias, and definition body (case-insensitive Chinese/English)
        s_def = run_cli(["search", "量子门", "--json"], self.data_root)
        self.assertEqual(s_def.returncode, 0, s_def.stderr)
        self.assertEqual([r["anchor"] for r in json.loads(s_def.stdout)["results"]], ["#^term-two"])

        s_alias = run_cli(["search", "migration", "--json"], self.data_root)
        self.assertEqual(s_alias.returncode, 0, s_alias.stderr)
        self.assertEqual([r["anchor"] for r in json.loads(s_alias.stdout)["results"]], ["#^device-mig"])

        # search excludes document_summary by default, includes with --include-summaries or --source
        s_sum_off = run_cli(["search", "样本文档", "--json"], self.data_root)
        self.assertEqual(s_sum_off.returncode, 1)
        s_sum_on = run_cli(["search", "样本文档", "--include-summaries", "--json"], self.data_root)
        self.assertEqual(s_sum_on.returncode, 0, s_sum_on.stderr)
        self.assertEqual(json.loads(s_sum_on.stdout)["results"][0]["source"], "document_summary")
        s_sum_src = run_cli(["search", "样本文档", "--source", "document_summary", "--json"], self.data_root)
        self.assertEqual(s_sum_src.returncode, 0, s_sum_src.stderr)
        self.assertEqual(json.loads(s_sum_src.stdout)["count"], 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
