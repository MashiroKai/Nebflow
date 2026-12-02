#!/usr/bin/env python3
"""Regression assertions for Windows launcher scripts & installer banner encoding."""
import os
from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[2]


class WindowsLauncherEncodingTests(unittest.TestCase):
    def test_cmd_launchers_are_ascii_and_pin_utf8(self):
        for rel in ("ops/bin/stand.cmd", "src/main/resources/launcher/stand.cmd"):
            p = ROOT / rel
            raw = p.read_bytes()
            text = raw.decode("ascii")  # must be pure ASCII
            self.assertIn("chcp 65001", text, rel)
            self.assertIn("-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8", text, rel)

    def test_ps1_template_pins_utf8(self):
        p = ROOT / "src/main/resources/launcher/stand.ps1"
        text = p.read_text(encoding="utf-8-sig")
        self.assertIn("[Console]::OutputEncoding = [System.Text.Encoding]::UTF8", text)
        self.assertIn("$OutputEncoding = [System.Text.Encoding]::UTF8", text)
        self.assertIn('"-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8"', text)

    def test_install_ps1_embeds_utf8_cmd_and_ps1_wrappers_with_bom(self):
        p = ROOT / "release/install.ps1"
        raw = p.read_bytes()
        self.assertTrue(raw.startswith(b"\xef\xbb\xbf"), "install.ps1 must keep UTF-8 BOM for PS 5.1")
        text = raw.decode("utf-8-sig")
        # stand.cmd block
        cmd_section = text.split("$cmdContent = @\"", 1)[1].split("\"@", 1)[0]
        self.assertIn("chcp 65001", cmd_section)
        self.assertIn("-Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8", cmd_section)
        # stand.ps1 block
        ps1_section = text.split("$wrapperContent = @\"", 1)[1].split("\"@", 1)[0]
        self.assertIn("[Console]::OutputEncoding = [System.Text.Encoding]::UTF8", ps1_section)
        self.assertIn('"-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8"', ps1_section)

    @unittest.skipUnless(os.name == "nt", "Windows-only PowerShell 5.1 host assertion")
    def test_install_ps1_banner_under_redirected_cp936_has_no_mojibake_or_qmarks(self):
        p = subprocess.run(
            [
                "powershell.exe",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                str(ROOT / "release/install.ps1"),
                "-BannerOnly",
            ],
            capture_output=True,
            timeout=30,
        )
        self.assertEqual(p.returncode, 0, p.stderr.decode("utf-8", errors="replace"))
        decoded = p.stdout.decode("gbk", errors="strict")
        self.assertNotIn("\ufffd", decoded)
        self.assertNotIn("?", decoded)
        self.assertIn("#", decoded)


if __name__ == "__main__":
    unittest.main()
