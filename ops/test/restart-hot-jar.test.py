#!/usr/bin/env python3
"""restart-hot-jar.test.py — **真 jar / 真装机形态**的隔离验收（同一 `--hot` 入口）。

与 restart-hot-portable.test.py 的分工（不是第二套证据，是同一个入口的下一档实物）:
  夹具套（portable）回答「编排纪律对不对」——五个用例全部用假 sbt + 假实例；
  本套回答「**已安装形态**能不能切」——被接管的旧实例与候选都是**真的 assembly jar**，
  起法逐字等于现网实测 argv（`java --add-opens=… -cp <jar> nebflow.Main --home … --port …
  --daemon-child`）。夹具不参与任何断言：这里出现的每个进程都是 java.exe。

判据全部来自外部观察（netstat 监听者、进程命令行、盘上 marker、state.json），不采信
控制器自己的说法。

用例（--case）:
  hop1-blocked     现网旧包**没有**在带排水门 + REQUIRE_GRACEFUL=1 ⇒ 首跳升级阻塞：
                   旧实例零信号、原样健康、状态落 preflight-failed（exit 3）。
  hop1-hardstop    同上但 REQUIRE_GRACEFUL=0 ⇒ 如实按 TERM→KILL 停旧、起候选并自证身份
                   （SHA+新 boot）；新实例**已带门**（升级真的落地了）。
  hop2-graceful    旧实例自己有门 ⇒ 走受支持的保存/排水/退出路径：shutdown-marker
                   (kind=graceful) 落盘、bootId 指旧 boot、旧进程自然退出（不是被 KILL）。
  bad-fingerprint  候选指纹不符 ⇒ 交权前闸拒绝（exit 2），旧实例未动。
  rollback         交权后失败（start_new_leg 处注入的中止点，与 v4.6 事故同一位置）⇒
                   受监督的独立恢复腿按 SHA 复原**已知可用旧包**，服务恢复且 sha 是旧包。

不双活：全程 0.1s 采样同端口监听者数，任何时刻出现 2 个即判失败（外加候选自己
bind 失败会直接退出——双活会被两层独立抓到）。
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import time

OPS = Path(__file__).resolve().parent.parent
REPO = OPS.parent
SCRIPT = OPS / 'stand-restart.sh'
PORT = int(os.environ.get('RESTART_JAR_PORT', '7338'))
CANARY_PORT = int(os.environ.get('RESTART_JAR_CANARY_PORT', '7381'))
PROTECTED = (6138, 8080, 8097)
WINDOWS = os.name == 'nt'
CREATE_NEW_PROCESS_GROUP = 0x00000200
DETACHED_PROCESS = 0x00000008


# ── runtime helpers (same discipline as the fixture suite) ───────────────────

def bash_exe():
    if not WINDOWS:
        return 'bash'
    candidate = os.environ.get('BASH') or '/usr/bin/bash'
    done = subprocess.run(['cygpath', '-w', candidate], capture_output=True,
                          encoding='utf-8', errors='replace')
    return (done.stdout or '').strip() or candidate


def bash_path(path):
    text = str(path)
    if not WINDOWS:
        return text
    done = subprocess.run(['cygpath', '-u', text], capture_output=True,
                          encoding='utf-8', errors='replace')
    return (done.stdout or '').strip() or text


def win_path(path):
    text = str(path)
    if not WINDOWS:
        return text
    done = subprocess.run(['cygpath', '-w', text], capture_output=True,
                          encoding='utf-8', errors='replace')
    return (done.stdout or '').strip() or text


def run_text(argv):
    done = subprocess.run(argv, capture_output=True, encoding='utf-8', errors='replace')
    return done.stdout, done.stderr, done.returncode


def sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def listeners(port):
    if WINDOWS:
        out = run_text(['netstat', '-ano'])[0] or ''
        hits = set()
        for line in out.splitlines():
            parts = line.split()
            if len(parts) >= 5 and parts[0] == 'TCP' and parts[3] == 'LISTENING':
                if parts[1].endswith(':%d' % port):
                    hits.add(parts[4])
        return len(hits)
    out = run_text(['lsof', '-nP', '-tiTCP:%d' % port, '-sTCP:LISTEN'])[0] or ''
    return len({line for line in out.split() if line})


def port_open(port):
    with socket.socket() as probe:
        probe.settimeout(0.5)
        return probe.connect_ex(('127.0.0.1', port)) == 0


def http_code(port, path, method='GET'):
    out = run_text(['curl', '-s', '-o', os.devnull, '-w', '%{http_code}', '-m', '5',
                    '-X', method, 'http://127.0.0.1:%d%s' % (port, path)])[0]
    return (out or '').strip()


def alive(pid):
    if WINDOWS:
        out = run_text(['tasklist', '/FI', 'PID eq %d' % pid, '/NH'])[0] or ''
        return str(pid) in out
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False


def cmdline(pid):
    if WINDOWS:
        out = run_text(['powershell.exe', '-NoProfile', '-NonInteractive', '-Command',
                        "(Get-CimInstance Win32_Process -Filter 'ProcessId=%d').CommandLine" % pid])[0]
        return (out or '').strip()
    out = run_text(['ps', '-p', str(pid), '-o', 'command='])[0]
    return (out or '').strip()


def served_jar(pid):
    line = cmdline(pid)
    if not line:
        return ''
    tokens = line.split()
    for i, token in enumerate(tokens[:-1]):
        if token in ('-cp', '-jar'):
            return tokens[i + 1]
    return ''


def created_ms(pid):
    if WINDOWS:
        out = run_text([sys.executable, str(OPS / 'stand-restart-winproc.py'),
                        'createdms', str(pid)])[0]
        return (out or '').strip()
    out = run_text(['ps', '-p', str(pid), '-o', 'etimes='])[0].strip()
    return str(int(time.time() * 1000) - int(out or 0) * 1000) if out else ''


def listener_pid(port):
    if WINDOWS:
        out = run_text(['netstat', '-ano'])[0] or ''
        for line in out.splitlines():
            parts = line.split()
            if len(parts) >= 5 and parts[0] == 'TCP' and parts[3] == 'LISTENING':
                if parts[1].endswith(':%d' % port):
                    return int(parts[4])
        return None
    out = run_text(['lsof', '-nP', '-tiTCP:%d' % port, '-sTCP:LISTEN'])[0] or ''
    first = (out.split() or [None])[0]
    return int(first) if first else None


def kill9(pid):
    if pid is None:
        return
    if WINDOWS:
        subprocess.run(['taskkill', '/PID', str(pid), '/F'], capture_output=True)
    else:
        try:
            os.kill(pid, 9)
        except ProcessLookupError:
            pass


def java_exe():
    home = os.environ.get('JAVA_HOME')
    if home:
        for name in ('java.exe', 'java'):
            cand = Path(home) / 'bin' / name
            if cand.exists():
                return str(cand)
    where = shutil.which('java')
    if not where:
        raise SystemExit('no java on PATH and JAVA_HOME unset')
    return where


class Case:
    def __init__(self, name):
        self.name = name
        self.root = Path(os.environ.get('RESTART_JAR_TMP',
                                        '/tmp/stand-restart-jar')).resolve() / name
        self.evidence = {'case': name, 'platform': sys.platform, 'checks': []}
        self.spawned = []

    def setup(self):
        shutil.rmtree(self.root, ignore_errors=True)
        (self.root / 'home/logs').mkdir(parents=True)
        (self.root / 'canary-home/logs').mkdir(parents=True)
        (self.root / 'tmp').mkdir()
        (self.root / 'packages').mkdir()

    def check(self, label, condition, detail=''):
        self.evidence['checks'].append({'check': label, 'pass': bool(condition),
                                        'detail': detail})
        print('  %-54s %s %s' % (label, 'PASS' if condition else 'FAIL', detail))
        return bool(condition)

    # ── the install-form launcher (byte-for-byte the deployed argv shape) ──
    def start_instance(self, jar, home, port, role):
        log = (self.root / ('%s.log' % role)).open('ab', buffering=0)
        argv = [win_path(java_exe()),
                '--add-opens=java.base/java.lang=ALL-UNNAMED',
                '-cp', win_path(jar),
                'nebflow.Main',
                '--home', win_path(home),
                '--port', str(port),
                '--daemon-child']
        env = dict(os.environ)
        env['NEBFLOW_HOME'] = win_path(home)
        env['NEBFLOW_GATEWAY_PORT'] = str(port)
        try:
            proc = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=log,
                                    stderr=subprocess.STDOUT, env=env,
                                    creationflags=(DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP)
                                    if WINDOWS else 0)
        finally:
            log.close()
        self.spawned.append(proc.pid)
        deadline = time.time() + 180
        while time.time() < deadline:
            if port_open(port) and http_code(port, '/api/health') == '200':
                return proc.pid
            time.sleep(0.5)
        raise SystemExit('%s instance never became ready (log %s)' % (role, self.root / ('%s.log' % role)))

    def controller_env(self, **extra):
        env = dict(os.environ)
        env.update({
            'STAND_HOME': bash_path(self.root / 'home'),
            'NEBFLOW_RESTART_PORT': str(PORT),
            'NEBFLOW_RESTART_CANARY_PORT': str(CANARY_PORT),
            'NEBFLOW_RESTART_CANARY_HOME': bash_path(self.root / 'canary-home'),
            'NEBFLOW_RESTART_TMPDIR': bash_path(self.root / 'tmp'),
            'NEBFLOW_RESTART_DIR': bash_path(REPO),
            'NEBFLOW_RESTART_LAUNCH': 'jar',
            'NEBFLOW_RESTART_CANDIDATE_JAR': bash_path(self.candidate),
            'NEBFLOW_RESTART_CANDIDATE_SHA256': self.candidate_sha,
            'NEBFLOW_RESTART_JAVA': bash_path(java_exe()),
            'NEBFLOW_RESTART_NO_NARROW_SBT': '1',
            'PYTHONIOENCODING': 'utf-8',
            'PYTHONUTF8': '1',
        })
        env.update(extra)
        return env

    def run_controller(self, extra_env=None, timeout=900):
        """Run the controller with its output going to FILES, not pipes.

        A pipe nobody drains fills at ~64 KB and then blocks the controller mid-stage
        (measured: the rollback case hung inside its EXIT-trap recovery leg). The test
        therefore never uses PIPE for the controller; it samples the world instead and
        reads the transcript afterwards."""
        started = time.time()
        out_path = self.root / 'controller.out'
        err_path = self.root / 'controller.err'
        with out_path.open('wb') as out, err_path.open('wb') as err:
            proc = subprocess.Popen([bash_exe(), bash_path(SCRIPT), '--hot'],
                                    env=self.controller_env(**(extra_env or {})),
                                    stdout=out, stderr=err,
                                    stdin=subprocess.DEVNULL)
            peak = 0
            trace = []
            while proc.poll() is None:
                n = listeners(PORT)
                peak = max(peak, n)
                trace.append([round(time.time() - started, 1), n])
                if time.time() - started > timeout:
                    proc.kill()
                    break
                time.sleep(0.1)
        out = out_path.read_text(encoding='utf-8', errors='replace')
        err = err_path.read_text(encoding='utf-8', errors='replace')
        peak = max(peak, listeners(PORT))
        self.evidence['peak_listeners'] = peak
        self.evidence['listener_trace'] = trace
        self.evidence['elapsed'] = round(time.time() - started, 1)
        self.evidence['stdout'] = out[-8000:]
        self.evidence['stderr'] = err[-4000:]
        return proc.returncode, out + err, peak, time.time() - started

    def state(self):
        path = self.root / 'tmp/stand-restart-state.json'
        try:
            return json.loads(path.read_text(encoding='utf-8'))
        except Exception:
            return {}

    def marker(self, home=None):
        path = (home or (self.root / 'home')) / 'shutdown-marker.json'
        try:
            return json.loads(path.read_text(encoding='utf-8'))
        except Exception:
            return {}

    def teardown(self):
        kill9(listener_pid(PORT))
        kill9(listener_pid(CANARY_PORT))
        for pid in self.spawned:
            kill9(pid)
        time.sleep(0.5)


# ── cases ───────────────────────────────────────────────────────────────────

def case_hop1_blocked(case):
    old = case.start_instance(case.old_jar, case.root / 'home', PORT, 'old')
    try:
        rc, text, peak, elapsed = case.run_controller(
            {'NEBFLOW_RESTART_REQUIRE_GRACEFUL': '1'}, timeout=300)
        ok = case.check('exit 3 (refused before handover)', rc == 3, 'rc=%s %.1fs' % (rc, elapsed))
        ok &= case.check('terminal line names the first-hop blocker', '首跳升级阻塞' in text)
        ok &= case.check('old instance untouched (same pid)', listener_pid(PORT) == old,
                         'pid=%s' % listener_pid(PORT))
        ok &= case.check('old instance still serving', http_code(PORT, '/api/health') == '200')
        ok &= case.check('no shutdown marker (nothing drained)', not case.marker())
        ok &= case.check('single listener throughout (peak=%d)' % peak, peak == 1)
        ok &= case.check('state phase = preflight-failed',
                         case.state().get('phase') == 'preflight-failed',
                         str(case.state().get('phase')))
        return ok
    finally:
        case.teardown()


def case_hop1_hardstop(case):
    old = case.start_instance(case.old_jar, case.root / 'home', PORT, 'old')
    old_start = created_ms(old)
    try:
        rc, text, peak, elapsed = case.run_controller(timeout=900)
        new = listener_pid(PORT)
        ok = case.check('exit 0', rc == 0, 'rc=%s %.1fs' % (rc, elapsed))
        ok &= case.check('terminal line 终态: 成功', '终态: 成功' in text)
        ok &= case.check('old instance gone', not alive(old))
        ok &= case.check('exactly one listener at end', listeners(PORT) == 1)
        ok &= case.check('never two listeners (0.1s sampling, peak=%d)' % peak, peak == 1)
        ok &= case.check('served jar fingerprint == candidate',
                         new is not None and served_jar(new) != '' and
                         sha256(served_jar(new)) == case.candidate_sha,
                         'sha=%s' % (sha256(served_jar(new))[:12] if new and served_jar(new) else 'none'))
        ok &= case.check('new boot (pid differs, creation instant later)',
                         new is not None and new != old and (created_ms(new) or '0') > (old_start or '0'),
                         '%s -> %s' % (old, new))
        ok &= case.check('upgrade landed: the new instance HAS the drain door',
                         http_code(PORT, '/api/shutdown') == '200')
        ok &= case.check('state phase = ready', case.state().get('phase') == 'ready',
                         str(case.state().get('phase')))
        return ok
    finally:
        case.teardown()


def case_hop2_graceful(case):
    old = case.start_instance(case.candidate, case.root / 'home', PORT, 'old')
    old_start = created_ms(old)
    try:
        rc, text, peak, elapsed = case.run_controller(timeout=900)
        new = listener_pid(PORT)
        marker = case.marker()
        ok = case.check('exit 0', rc == 0, 'rc=%s %.1fs' % (rc, elapsed))
        ok &= case.check('terminal line 终态: 成功', '终态: 成功' in text)
        ok &= case.check('drain/exit used the in-band door', '在带排水门已受理' in text)
        case.evidence['shutdown_marker'] = marker
        ok &= case.check('shutdown marker kind=graceful (the product hook ran)',
                         marker.get('kind') == 'graceful', json.dumps(marker, ensure_ascii=False))
        ok &= case.check('marker bootId names the OLD boot (pid suffix)',
                         str(marker.get('bootId', '')).endswith('-%d' % old),
                         str(marker.get('bootId')))
        ok &= case.check('old instance exited by itself (gone)', not alive(old))
        ok &= case.check('exactly one listener at end', listeners(PORT) == 1)
        ok &= case.check('never two listeners (peak=%d)' % peak, peak == 1)
        ok &= case.check('served jar fingerprint == candidate',
                         new is not None and served_jar(new) != '' and
                         sha256(served_jar(new)) == case.candidate_sha)
        ok &= case.check('new boot (pid differs, creation instant later)',
                         new is not None and new != old and (created_ms(new) or '0') > (old_start or '0'),
                         '%s -> %s' % (old, new))
        detail = str(case.state().get('detail', ''))
        ok &= case.check('state records exit=door', 'exit=door' in detail, detail)
        return ok
    finally:
        case.teardown()


def case_bad_fingerprint(case):
    old = case.start_instance(case.old_jar, case.root / 'home', PORT, 'old')
    try:
        rc, text, peak, elapsed = case.run_controller(
            {'NEBFLOW_RESTART_CANDIDATE_SHA256': '0' * 64}, timeout=300)
        ok = case.check('exit 2 (preflight gate)', rc == 2, 'rc=%s' % rc)
        ok &= case.check('reason is the fingerprint', '指纹不符' in text)
        ok &= case.check('old instance untouched (same pid)', listener_pid(PORT) == old)
        ok &= case.check('old instance still serving', http_code(PORT, '/api/health') == '200')
        ok &= case.check('no shutdown marker', not case.marker())
        ok &= case.check('single listener throughout (peak=%d)' % peak, peak == 1)
        ok &= case.check('state phase = preflight-failed',
                         case.state().get('phase') == 'preflight-failed')
        return ok
    finally:
        case.teardown()


def case_rollback(case):
    old = case.start_instance(case.old_jar, case.root / 'home', PORT, 'old')
    old_sha = sha256(case.old_jar)
    try:
        # The abort point is the v4.6 crash site: the old instance is already gone, the
        # new leg has not been spawned. Real jars on both sides; only the *moment* is injected.
        rc, text, peak, elapsed = case.run_controller(
            {'STAND_RESTART_TEST_ABORT_AT': 'start-leg'}, timeout=900)
        new = listener_pid(PORT)
        ok = case.check('exit 0 (recovered, not "stopped but not started")', rc == 0,
                        'rc=%s %.1fs' % (rc, elapsed))
        ok &= case.check('terminal line announces the rollback', '已回滚' in text)
        ok &= case.check('old instance gone', not alive(old))
        ok &= case.check('exactly one listener at end', listeners(PORT) == 1)
        ok &= case.check('never two listeners (peak=%d)' % peak, peak == 1)
        served = sha256(served_jar(new)) if new and served_jar(new) else ''
        case.evidence['served_sha'] = served
        case.evidence['old_sha'] = old_sha
        ok &= case.check('served package is the KNOWN-GOOD OLD one, not the candidate',
                         served == old_sha and served != case.candidate_sha)
        ok &= case.check('state phase = rolled-back',
                         case.state().get('phase') == 'rolled-back',
                         str(case.state().get('phase')))
        intent = case.root / 'tmp/stand-restart-recovery.json'
        ok &= case.check('recovery intent landed (who/what/why)',
                         intent.exists() and
                         json.loads(intent.read_text(encoding='utf-8')).get('recoverySha256') == old_sha)
        return ok
    finally:
        case.teardown()


CASES = {
    'hop1-blocked': case_hop1_blocked,
    'hop1-hardstop': case_hop1_hardstop,
    'hop2-graceful': case_hop2_graceful,
    'bad-fingerprint': case_bad_fingerprint,
    'rollback': case_rollback,
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--case', required=True, choices=sorted(CASES))
    parser.add_argument('--old-jar', required=True,
                        help='the package the old instance serves (deployed/known-good)')
    parser.add_argument('--candidate', required=True, help='the candidate assembly jar')
    parser.add_argument('--candidate-sha256', default='')
    parser.add_argument('--out', default='')
    args = parser.parse_args()
    for port in (PORT, CANARY_PORT):
        if port in PROTECTED:
            raise SystemExit('test port %d collides with a protected port' % port)
    if listeners(PORT) or listeners(CANARY_PORT):
        raise SystemExit('port %d/%d already in use (refusing to disturb it)' % (PORT, CANARY_PORT))
    case = Case(args.case)
    case.old_jar = Path(args.old_jar)
    case.candidate = Path(args.candidate)
    case.candidate_sha = args.candidate_sha256 or sha256(case.candidate)
    if args.candidate_sha256 and args.candidate_sha256 != sha256(case.candidate):
        case.candidate_sha = args.candidate_sha256     # the negative control wants the WRONG sha
    case.setup()
    print('[%s] root %s' % (args.case, case.root))
    print('[%s] old=%s sha=%s' % (args.case, case.old_jar, sha256(case.old_jar)))
    print('[%s] candidate=%s sha=%s' % (args.case, case.candidate, case.candidate_sha))
    started = time.time()
    passed = CASES[args.case](case)
    case.evidence['passed'] = bool(passed)
    case.evidence['seconds'] = round(time.time() - started, 1)
    out = Path(args.out) if args.out else case.root / 'evidence.json'
    out.write_text(json.dumps(case.evidence, ensure_ascii=False, indent=2), encoding='utf-8')
    print('[%s] %s in %.1fs -> %s' % (args.case, 'PASS' if passed else 'FAIL',
                                      case.evidence['seconds'], out))
    return 0 if passed else 1


if __name__ == '__main__':
    sys.exit(main())
