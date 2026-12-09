#!/usr/bin/env python3
"""restart-cli-sync-gate.test.py — Unit/integration tests for anti-rollback CLI sync & dual-version gate in ops/stand-restart.sh."""

import hashlib
import http.server
import json
import os
from pathlib import Path
import shutil
import socketserver
import subprocess
import sys
import tempfile
import threading
import unittest


OPS_DIR = Path(__file__).resolve().parent.parent
RESTART_SH = OPS_DIR / "stand-restart.sh"
WINDOWS = os.name == "nt"


def bash_exe():
    if not WINDOWS:
        return "bash"
    candidate = os.environ.get("BASH") or r"C:\Program Files\Git\bin\bash.exe"
    if os.path.exists(candidate):
        return candidate
    return "bash"


def bash_path(p: Path) -> str:
    s = str(p)
    if not WINDOWS:
        return s
    done = subprocess.run(["cygpath", "-u", s], capture_output=True, encoding="utf-8", errors="replace")
    return (done.stdout or "").strip() or s.replace("\\", "/")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


class _HealthHandler(http.server.BaseHTTPRequestHandler):
    health_version = "2026.12.09-beta.4"

    def do_GET(self):
        if self.path == "/api/health":
            body = json.dumps({"status": "ok", "version": self.health_version}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_response(404)
            self.end_headers()

    def log_message(self, format, *args):
        return


def extract_helper_block() -> str:
    text = RESTART_SH.read_text(encoding="utf-8")
    start_marker = "# 从 CANDIDATE_JAR 文件名提取目标版本号"
    end_marker = "# 旧腿身份与「可回滚到的可用旧包」"
    start_idx = text.index(start_marker)
    end_idx = text.index(end_marker)
    return text[start_idx:end_idx]


HELPER_BLOCK = extract_helper_block()


def run_bash_harness(script_body: str) -> subprocess.CompletedProcess:
    adapter = OPS_DIR / ("stand-restart-os.win.sh" if WINDOWS else "stand-restart-os.sh")
    full_script = f"""set -u
set -o pipefail
NEBFLOW_BIN_DIR="{bash_path(OPS_DIR)}"
. "{bash_path(adapter)}"
stage() {{ echo "$*"; }}
state_write() {{ echo "STATE:$*"; }}
abandon_restart() {{ echo "ABANDON:$*"; exit 43; }}
sha256_of() {{ os_sha256 "$1" 2>/dev/null; }}
normalize_path() {{
  local p="$1"
  [[ -n "$p" ]] || {{ echo ""; return 0; }}
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -u "$p" 2>/dev/null || printf '%s' "$p"
  else
    printf '%s' "$p"
  fi
}}
LAUNCH_FORM="jar"
PORT="7399"
NF_HOME=""
CANDIDATE_JAR=""
CANDIDATE_SHA_ACTUAL=""
RECOVERY_POINT="none"
CLI_INSTALL_DIR=""
CLI_BIN=""
TARGET_VERSION=""
SKIP_CLI_SYNC=0
VERIFY_DUAL=1
CLI_SYNC_DONE=0
CLI_SYNCED_JAR=""
CLI_PREV_VERSION=""
CLI_PREV_VERSION_EXISTED=0
{HELPER_BLOCK}
rollback_to_known_good() {{
  local reason="$1"
  restore_cli_install_dir
  echo "ROLLBACK_TRIGGERED:$reason"
  exit 42
}}
{script_body}
"""
    with tempfile.NamedTemporaryFile("w", suffix=".sh", delete=False, encoding="utf-8") as tf:
        tf.write(full_script)
        tf_path = Path(tf.name)
    try:
        return subprocess.run(
            [bash_exe(), bash_path(tf_path)],
            capture_output=True,
            encoding="utf-8",
            errors="replace",
        )
    finally:
        tf_path.unlink(missing_ok=True)


class RestartCliSyncGateTests(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="stand-cli-sync-test-"))

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_flat_cli_sync_and_backup(self):
        cli_dir = self.tmp / "cli-flat"
        cli_dir.mkdir()
        (cli_dir / "current-version").write_text("2026.12.06-beta.6\n", encoding="utf-8")
        old_beta = cli_dir / "stand-assembly-2026.12.06-beta.6.jar"
        old_beta.write_bytes(b"old-beta-jar")
        stale_same_name = cli_dir / "stand-assembly-2026.12.09-beta.4.jar"
        stale_bytes = b"stale-same-name-jar"
        stale_same_name.write_bytes(stale_bytes)

        cand_jar = self.tmp / "stand-assembly-2026.12.09-beta.4.jar"
        cand_bytes = b"fresh-candidate-jar-v4"
        cand_jar.write_bytes(cand_bytes)
        cand_sha = sha256_bytes(cand_bytes)

        res = run_bash_harness(f"""
CANDIDATE_JAR="{bash_path(cand_jar)}"
CANDIDATE_SHA_ACTUAL="{cand_sha}"
CLI_INSTALL_DIR="{bash_path(cli_dir)}"
sync_cli_install_dir
""")
        self.assertEqual(res.returncode, 0, msg=res.stdout + "\n" + res.stderr)
        self.assertEqual((cli_dir / "current-version").read_text(encoding="utf-8").strip(), "2026.12.09-beta.4")
        self.assertEqual((cli_dir / "previous-version").read_text(encoding="utf-8").strip(), "2026.12.06-beta.6")
        self.assertEqual(sha256_bytes(stale_same_name.read_bytes()), cand_sha)
        self.assertTrue(old_beta.exists())
        backups = list((cli_dir / "backups").glob("jar-sync-*/stand-assembly-2026.12.09-beta.4.jar"))
        self.assertEqual(len(backups), 1)
        self.assertEqual(sha256_bytes(backups[0].read_bytes()), sha256_bytes(stale_bytes))

    def test_versioned_cli_sync(self):
        cli_dir = self.tmp / "cli-versioned"
        (cli_dir / "versions" / "2026.12.06-beta.6").mkdir(parents=True)
        (cli_dir / "current-version").write_text("2026.12.06-beta.6\n", encoding="utf-8")

        cand_jar = self.tmp / "stand-assembly-2026.12.09-beta.4.jar"
        cand_bytes = b"versioned-candidate-jar"
        cand_jar.write_bytes(cand_bytes)
        cand_sha = sha256_bytes(cand_bytes)

        res = run_bash_harness(f"""
CANDIDATE_JAR="{bash_path(cand_jar)}"
CANDIDATE_SHA_ACTUAL="{cand_sha}"
CLI_INSTALL_DIR="{bash_path(cli_dir)}"
sync_cli_install_dir
""")
        self.assertEqual(res.returncode, 0, msg=res.stdout + "\n" + res.stderr)
        synced = cli_dir / "versions" / "2026.12.09-beta.4" / "stand-assembly-2026.12.09-beta.4.jar"
        self.assertTrue(synced.exists())
        self.assertEqual(sha256_bytes(synced.read_bytes()), cand_sha)
        self.assertEqual((cli_dir / "current-version").read_text(encoding="utf-8").strip(), "2026.12.09-beta.4")
        self.assertEqual((cli_dir / "previous-version").read_text(encoding="utf-8").strip(), "2026.12.06-beta.6")

    def _with_mock_server(self, health_ver: str, cli_ver: str):
        class Handler(_HealthHandler):
            health_version = health_ver

        httpd = socketserver.TCPServer(("127.0.0.1", 0), Handler)
        port = httpd.server_address[1]
        t = threading.Thread(target=httpd.serve_forever, daemon=True)
        t.start()

        cli_dir = self.tmp / "cli-gate"
        cli_dir.mkdir(exist_ok=True)
        (cli_dir / "current-version").write_text("2026.12.06-beta.6\n", encoding="utf-8")
        cand_jar = self.tmp / "stand-assembly-2026.12.09-beta.4.jar"
        cand_bytes = b"gate-candidate-jar"
        cand_jar.write_bytes(cand_bytes)
        cand_sha = sha256_bytes(cand_bytes)

        mock_cli = self.tmp / "mock-stand.sh"
        mock_cli.write_text(f"#!/bin/bash\necho 'stand {cli_ver}'\n", encoding="utf-8")
        mock_cli.chmod(0o755)

        try:
            res = run_bash_harness(f"""
PORT="{port}"
CANDIDATE_JAR="{bash_path(cand_jar)}"
CANDIDATE_SHA_ACTUAL="{cand_sha}"
CLI_INSTALL_DIR="{bash_path(cli_dir)}"
CLI_BIN="{bash_path(mock_cli)}"
sync_cli_install_dir
verify_dual_version_gate "{port}"
""")
            return res, cli_dir
        finally:
            httpd.shutdown()
            httpd.server_close()

    def test_dual_verify_pass(self):
        res, cli_dir = self._with_mock_server("2026.12.09-beta.4", "2026.12.09-beta.4")
        self.assertEqual(res.returncode, 0, msg=res.stdout + "\n" + res.stderr)
        self.assertIn("双核验门禁通过", res.stdout)
        self.assertEqual((cli_dir / "current-version").read_text(encoding="utf-8").strip(), "2026.12.09-beta.4")

    def test_dual_verify_health_mismatch_restores_pointer(self):
        res, cli_dir = self._with_mock_server("2026.12.06-beta.6", "2026.12.09-beta.4")
        self.assertEqual(res.returncode, 42, msg=res.stdout + "\n" + res.stderr)
        self.assertIn("ROLLBACK_TRIGGERED:health version mismatch", res.stdout)
        self.assertEqual((cli_dir / "current-version").read_text(encoding="utf-8").strip(), "2026.12.06-beta.6")

    def test_dual_verify_cli_mismatch_restores_pointer(self):
        res, cli_dir = self._with_mock_server("2026.12.09-beta.4", "2026.12.06-beta.6")
        self.assertEqual(res.returncode, 42, msg=res.stdout + "\n" + res.stderr)
        self.assertIn("ROLLBACK_TRIGGERED:cli version mismatch", res.stdout)
        self.assertEqual((cli_dir / "current-version").read_text(encoding="utf-8").strip(), "2026.12.06-beta.6")


if __name__ == "__main__":
    unittest.main(verbosity=2)
