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
        # POSIX/bash shim block
        sh_section = text.split("$shContent = @\"", 1)[1].split("\"@", 1)[0]
        self.assertIn("#!/usr/bin/env sh", sh_section)
        self.assertIn("MSYS_NO_PATHCONV=1", sh_section)
        self.assertIn("WriteAllText($shPath", text)

    def test_posix_bash_shim_template_is_ascii_lf_no_bom(self):
        p = ROOT / "src/main/resources/launcher/stand"
        raw = p.read_bytes()
        self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), "POSIX shim must not have UTF-8 BOM")
        self.assertNotIn(b"\r\n", raw, "POSIX shim must use LF-only line endings")
        text = raw.decode("ascii")
        self.assertTrue(text.startswith("#!/usr/bin/env sh\n"))
        self.assertIn("MSYS_NO_PATHCONV=1", text)
        self.assertIn('exec "$CMD_EXE" /d /c "$CMD_WIN" "$@"', text)

    @unittest.skipUnless(os.name == "nt", "Windows-only MINGW/Git Bash shim execution")
    def test_posix_bash_shim_forwards_args_and_exit_code_in_temp_dir(self):
        import shutil
        import tempfile

        bash = shutil.which("bash")
        if not bash:
            self.skipTest("bash not found on PATH")
        src_shim = ROOT / "src/main/resources/launcher/stand"
        with tempfile.TemporaryDirectory(prefix="stand-bash-shim-") as tmp:
            tmp_dir = Path(tmp)
            mock_cmd = tmp_dir / "stand.cmd"
            mock_cmd.write_text(
                "@echo off\r\n"
                "echo ARGS:%*\r\n"
                "if \"%1\"==\"--fail\" exit /b 42\r\n"
                "exit /b 0\r\n",
                encoding="ascii",
            )
            shim_dst = tmp_dir / "stand"
            shim_dst.write_bytes(src_shim.read_bytes())

            p_ok = subprocess.run(
                [bash, "-lc", f'"{shim_dst.as_posix()}" --help --json /api/bots'],
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(p_ok.returncode, 0, p_ok.stderr)
            self.assertIn("ARGS:--help --json /api/bots", p_ok.stdout)

            p_fail = subprocess.run(
                [bash, "-lc", f'"{shim_dst.as_posix()}" --fail'],
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(p_fail.returncode, 42, p_fail.stderr)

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
