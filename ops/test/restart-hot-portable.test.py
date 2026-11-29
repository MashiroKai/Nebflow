#!/usr/bin/env python3
"""restart-hot-portable.test.py — 同命令入口（ops/stand-restart.sh --hot）的隔离验收。

它驱动**真正的** ops/stand-restart.sh --hot，只把三样东西换成夹具：编译/起实例的 sbt
（fake-sbt.sh）、被接管的实例（instance.py）、以及隔离数据根与端口。编排、护栏、adapter
全部是生产件原样。因此在 macOS 与 Windows 上跑的是同一份编排与各自的 adapter。

用例（--case）:
  ok               正常接管：canary 先证明新代码能起，旧实例随其后退场；不双活
  bad-compile      坏候选（编译不过）：旧实例一动不动，零动作
  abort-window     「已杀、未起」窗口内异常退出：EXIT 兜底把它拉起来并记账
  abort-window-bad 同上但兜底也起不来：如实记「已停未起」，不重放、不假装成功
  detach           调用者在实例树内/强制脱离：脱离后接管仍成功，调用方立即返回

断言口径（逐条对应用户验收面）:
  - 同一条命令入口（同一个脚本文件、同一个 --hot 旗标）成功接管
  - 旧实例在「新代码被证明能起」之前不退（canary ready 早于旧实例 term/exit）
  - 接管失败 = 旧实例不被杀（零动作），不靠回滚脚本
  - 兜底拉起成功/失败都如实记账，且**不重复**起第二个（leg 启动记录恰好一条）
  - 任何时刻同端口只有一个监听者（采样 + 夹具侧强制）
未知结局（控制器被 SIGKILL/OOM 打断）不重放：由 abort-window 的「窗口外不动作」与
「窗口内只动作一次」两条断言代表；控制器进程暴力死亡的场景由 abort-window-bad 覆盖其
「已停未起」终态，不重跑整轮。
"""
import argparse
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
FIXTURES = OPS / 'test/fixtures/restart-hot'
PORT = int(os.environ.get('RESTART_HOT_PORT', '7138'))
CANARY_PORT = int(os.environ.get('RESTART_HOT_CANARY_PORT', '7181'))
PROTECTED = (6138, 8080, 8097)
WINDOWS = os.name == 'nt'


def bash_exe():
    """The MSYS/Git-Bash binary itself.

    Do not trust `bash` on PATH: for a *native* Windows interpreter that resolves to
    C:\\Windows\\System32\\bash.exe (WSL), where /d/... does not exist. The controller
    must run under the same shell family as the adapter it exercises."""
    if not WINDOWS:
        return 'bash'
    candidate = os.environ.get('BASH') or '/usr/bin/bash'
    done = subprocess.run(['cygpath', '-w', candidate], capture_output=True,
                          encoding='utf-8', errors='replace')
    return (done.stdout or '').strip() or candidate


def bash_path(path):
    """Path a bash builtin can open: MSYS/Git-Bash does not resolve 'D:/...' for its own
    script argument, so convert through cygpath (the runtime's own translator)."""
    text = path.as_posix() if isinstance(path, Path) else path
    if not WINDOWS:
        return text
    done = subprocess.run(['cygpath', '-u', text], capture_output=True,
                          encoding='utf-8', errors='replace')
    return done.stdout.strip() or text


def run_text(argv):
    """subprocess with a fixed encoding: Chinese Windows consoles are cp936, and a
    single undecodable byte must never break an assertion."""
    done = subprocess.run(argv, capture_output=True, encoding='utf-8', errors='replace')
    return done.stdout, done.stderr, done.returncode


def listeners(port):
    """How many processes currently LISTEN on the port (0/1/2+), platform-agnostic."""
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


def timeline(root):
    path = root / 'timeline.jsonl'
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding='utf-8').splitlines() if line]


def first(rows, event, role=None):
    for row in rows:
        if row.get('event') == event and (role is None or row.get('role') == role):
            return row
    return None


class _Done:
    def __init__(self, returncode, stdout, stderr):
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr


class _Proc:
    """Stand-in for Popen: the launcher detaches, so only the pid is meaningful."""

    def __init__(self, pid):
        self.pid = int(pid)


class Case:
    def __init__(self, name):
        self.name = name
        self.root = Path(os.environ.get('RESTART_HOT_TMP',
                                        '/tmp/stand-restart-hot')).resolve() / name
        self.evidence = {'case': name, 'checks': []}

    def setup(self):
        shutil.rmtree(self.root, ignore_errors=True)
        (self.root / 'home/logs').mkdir(parents=True)
        (self.root / 'tmp').mkdir()
        for fixture in ('instance.py', 'fake-sbt.sh'):
            shutil.copy(FIXTURES / fixture, self.root / fixture)
        os.chmod(self.root / 'fake-sbt.sh', 0o755)

    def check(self, label, condition, detail=''):
        self.evidence['checks'].append({'check': label, 'pass': bool(condition),
                                        'detail': detail})
        print('  %-46s %s %s' % (label, 'PASS' if condition else 'FAIL', detail))
        return bool(condition)

    def env(self, **extra):
        env = dict(os.environ)
        # as_posix(): the controller is bash; a backslash path arrives as escape soup.
        env.update({
            'STAND_HOME': bash_path(self.root / 'home'),
            'NEBFLOW_RESTART_PORT': str(PORT),
            'NEBFLOW_RESTART_CANARY_PORT': str(CANARY_PORT),
            'NEBFLOW_RESTART_TMPDIR': bash_path(self.root / 'tmp'),
            'NEBFLOW_RESTART_DIR': bash_path(REPO),
            'NEBFLOW_RESTART_SBT_BIN': bash_path(self.root / 'fake-sbt.sh'),
            'NEBFLOW_RESTART_NO_NARROW_SBT': '1',   # 宿主实例 cwd 也在仓内：隔离验证绝不碰它
            'FIXTURE_ROOT': bash_path(self.root),
            'FIXTURE_CANARY_PORT': str(CANARY_PORT),
            'PYTHONIOENCODING': 'utf-8',
        })
        env.update(extra)
        return env

    def start_old(self):
        """Start the instance that is about to be taken over.

        Launched through bash and left behind: the test runner must never be the
        instance's parent on POSIX, or the exited process stays a zombie and the
        controller's process-table verification (kill -0) sees a survivor forever
        — a test artifact, not a restart defect."""
        launcher = self.root / 'launch-old.sh'
        launcher.write_text(
            '#!/bin/bash\n'
            'export FIXTURE_ROOT=%s\n'
            'export FIXTURE_ROLE=old\n'
            'nohup %s %s --port %d >>%s 2>&1 &\n'
            'echo $!\n' % (
                # as_posix(): both a native interpreter (Windows) and bash accept it,
                # while bash_path() would hand a native interpreter a Cygwin path.
                self.root.as_posix(), sys.executable.replace('\\', '/'),
                (self.root / 'instance.py').as_posix(), PORT,
                (self.root / 'old.log').as_posix()), encoding='utf-8')
        os.chmod(launcher, 0o755)
        subprocess.run([bash_exe(), bash_path(launcher)], env=self.env(),
                       capture_output=True, timeout=30)
        deadline = time.time() + 30
        while time.time() < deadline:
            if port_open(PORT):
                row = first(timeline(self.root), 'start', 'old')
                if row:
                    return _Proc(row['pid'])
            time.sleep(0.1)
        raise SystemExit('old instance never became ready')

    def run_script(self, extra_env=None, timeout=420, watch_pid=None):
        """Run the controller and independently sample the world it acts on.

        The samples are the ordering evidence: on Windows a process stopped by
        TerminateProcess never runs a handler, so a dying fixture cannot be trusted to
        report its own exit — the observer must see it instead."""
        started = time.time()
        proc = subprocess.Popen([bash_exe(), bash_path(SCRIPT), '--hot'],
                                env=self.env(**(extra_env or {})),
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                encoding='utf-8', errors='replace')
        trace = []
        while proc.poll() is None:
            trace.append({'t': time.time() - started,
                          'old_alive': _alive(watch_pid) if watch_pid else None,
                          'listeners': listeners(PORT)})
            if time.time() - started > timeout:
                proc.kill()
                break
            time.sleep(0.1)
        out, err = proc.communicate()
        self.evidence['trace'] = trace
        return _Done(proc.returncode, out or '', err or ''), time.time() - started

    def samplers(self, seconds):
        peak = 0
        end = time.time() + seconds
        while time.time() < end:
            peak = max(peak, listeners(PORT))
            time.sleep(0.1)
        return peak

    def detach_logs(self):
        return sorted((self.root / 'home/logs').glob('restart-detach-*.log'))


def stop_everything(root, pids):
    """Teardown: never leave fixtures holding ports for the next case."""
    for pid in pids:
        if pid is None:
            continue
        if WINDOWS:
            subprocess.run(['taskkill', '/PID', str(pid), '/F'], capture_output=True)
        else:
            try:
                os.kill(pid, 9)
            except ProcessLookupError:
                pass


def case_ok(case):
    old = case.start_old()
    try:
        done, elapsed = case.run_script(watch_pid=old.pid)
        text = done.stdout + done.stderr
        trace = case.evidence['trace']
        rows = timeline(case.root)
        canary_ready = first(rows, 'ready', 'canary')
        leg_starts = [r for r in rows if r.get('event') == 'start' and r.get('role') == 'leg']
        leg_attempts = [r for r in rows if r.get('event') == 'leg-attempt'
                        and r.get('role') == 'leg']
        t0 = rows[0]['t'] if rows else 0.0
        ok = case.check('exit code 0', done.returncode == 0,
                        'rc=%s %.1fs' % (done.returncode, elapsed))
        ok &= case.check('terminal line 终态: 成功', '终态: 成功' in text)
        ok &= case.check('canary proved the candidate can start', canary_ready is not None)
        # Ordering is read off the independent observer, never off the dying process:
        # the last moment the old instance was still alive must come after the canary
        # readiness proof, and the takeover must be finished by the same observer.
        alive_until = None
        if canary_ready:
            offset = canary_ready['t'] - t0
            alive_after = [s for s in trace if s['old_alive'] and s['t'] >= offset]
            alive_until = max((s['t'] for s in alive_after), default=None)
        ok &= case.check('old instance still alive after the canary proof',
                         bool(alive_until), 'alive_until=%.1fs' % (alive_until or -1))
        ok &= case.check('exactly one new leg started', len(leg_starts) == 1,
                         'leg_starts=%d' % len(leg_starts))
        ok &= case.check('leg attempted once (no replay)', len(leg_attempts) == 1,
                         'leg_attempts=%d' % len(leg_attempts))
        ok &= case.check('single listener at end', listeners(PORT) == 1)
        ok &= case.check('old process gone at end', not _alive(old.pid))
        peak = max((s['listeners'] for s in trace), default=0)
        ok &= case.check('never two listeners (0.1s sampling)', peak <= 1, 'peak=%d' % peak)
        case.evidence['timeline'] = rows
        return ok, done
    finally:
        (case.root / 'stop').write_text('stop')
        stop_everything(case.root, [old.pid])


def _alive(pid):
    if WINDOWS:
        out = run_text(['tasklist', '/FI', 'PID eq %d' % pid, '/NH'])[0] or ''
        return str(pid) in out
    try:
        os.kill(pid, 0)
        return True
    except ProcessLookupError:
        return False


def case_bad_compile(case):
    old = case.start_old()
    try:
        done, _ = case.run_script({'FAKE_SBT_MODE': 'bad-compile'}, watch_pid=old.pid)
        text = done.stdout + done.stderr
        ok = case.check('exit code non-zero (refused)', done.returncode != 0,
                        'rc=%s' % done.returncode)
        ok &= case.check('terminal line 终态: 失败', '终态: 失败' in text)
        ok &= case.check('reason is the compile preflight', '编译预检未过' in text)
        ok &= case.check('old instance untouched (same pid, serving)',
                         _alive(old.pid) and port_open(PORT))
        rows = timeline(case.root)
        ok &= case.check('no new leg instantiated',
                         not [r for r in rows if r.get('event') == 'start'
                              and r.get('role') == 'leg'])
        ok &= case.check('no canary instantiated',
                         not [r for r in rows if r.get('event') == 'start'
                              and r.get('role') == 'canary'])
        case.evidence['timeline'] = rows
        return ok, done
    finally:
        (case.root / 'stop').write_text('stop')
        stop_everything(case.root, [old.pid])


def case_abort(case, expect_recovery):
    old = case.start_old()
    try:
        env = {'STAND_RESTART_TEST_ABORT_AT': 'start-leg'}
        if not expect_recovery:
            env['FAKE_SBT_MODE'] = 'broken-leg'
        done, elapsed = case.run_script(env, timeout=420, watch_pid=old.pid)
        text = done.stdout + done.stderr
        time.sleep(1.0)
        at_end = listeners(PORT)
        markers = sorted((case.root / 'home/logs').glob('restart-abort-*.marker'))
        rows = timeline(case.root)
        # Count *attempts*, not instances: in the broken case the fallback ran and died
        # before binding, which is exactly the "attempted once, never replayed" evidence.
        leg_starts = [r for r in rows if r.get('event') == 'leg-attempt'
                      and r.get('role') == 'leg']
        ok = case.check('abort marker written', len(markers) == 1, 'markers=%d' % len(markers))
        if markers:
            marker = markers[0].read_text(encoding='utf-8')
            ok &= case.check('marker states the terminal verdict',
                             ('兜底已拉起' if expect_recovery else '实例当前未运行') in marker)
            case.evidence['marker'] = marker
        ok &= case.check('no replay: leg attempted exactly once',
                         len(leg_starts) == 1, 'leg_attempts=%d' % len(leg_starts))
        if expect_recovery:
            ok &= case.check('terminal line 兜底已拉起', 'EXIT 兜底拉起' in text)
            ok &= case.check('port serving after fallback', at_end == 1, 'listeners=%d' % at_end)
        else:
            ok &= case.check('terminal line 已停未起', '已停未起' in text)
            ok &= case.check('port not serving (honest)', at_end == 0, 'listeners=%d' % at_end)
        ok &= case.check('old instance gone in both abort cases', _alive(old.pid) is False
                         if not WINDOWS else not _alive(old.pid))
        case.evidence['timeline'] = rows
        case.evidence['elapsed'] = elapsed
        return ok, done
    finally:
        (case.root / 'stop').write_text('stop')
        stop_everything(case.root, [old.pid])


def case_detach(case):
    old = case.start_old()
    try:
        done, elapsed = case.run_script({'NEBFLOW_RESTART_FORCE_DETACH': '1'}, timeout=60)
        ok = case.check('caller returned immediately', elapsed < 30, '%.1fs' % elapsed)
        ok &= case.check('caller exit code 0', done.returncode == 0, 'rc=%s' % done.returncode)
        deadline = time.time() + 240
        logs = []
        while time.time() < deadline:
            logs = case.detach_logs()
            if logs and '终态:' in logs[-1].read_text(encoding='utf-8', errors='replace'):
                break
            time.sleep(0.5)
        body = logs[-1].read_text(encoding='utf-8', errors='replace') if logs else ''
        case.evidence['detach_log_tail'] = body[-2000:]
        ok &= case.check('detached controller wrote its own log', bool(logs),
                         str(logs[-1]) if logs else 'none')
        ok &= case.check('detached run reached a terminal verdict', '终态:' in body)
        ok &= case.check('takeover succeeded from the detached controller',
                         '终态: 成功' in body)
        ok &= case.check('single listener at end', listeners(PORT) == 1)
        case.evidence['elapsed'] = elapsed
        return ok, None
    finally:
        (case.root / 'stop').write_text('stop')
        stop_everything(case.root, [old.pid])


CASES = {
    'ok': lambda c: case_ok(c),
    'bad-compile': lambda c: case_bad_compile(c),
    'abort-window': lambda c: case_abort(c, True),
    'abort-window-bad': lambda c: case_abort(c, False),
    'detach': lambda c: case_detach(c),
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--case', required=True, choices=sorted(CASES))
    parser.add_argument('--out', default='')
    args = parser.parse_args()
    for port in (PORT, CANARY_PORT):
        if port in PROTECTED:
            raise SystemExit('fixture port %d collides with a protected port' % port)
    case = Case(args.case)
    case.setup()
    print('[%s] fixture root %s' % (args.case, case.root))
    started = time.time()
    ok, done = CASES[args.case](case)
    case.evidence['passed'] = bool(ok)
    case.evidence['seconds'] = round(time.time() - started, 1)
    case.evidence['stdout_tail'] = (done.stdout[-4000:] if done else '')
    case.evidence['stderr_tail'] = (done.stderr[-2000:] if done else '')
    out = Path(args.out) if args.out else case.root / 'evidence.json'
    out.write_text(json.dumps(case.evidence, ensure_ascii=False, indent=2), encoding='utf-8')
    print('[%s] %s in %.1fs -> %s' % (args.case, 'PASS' if ok else 'FAIL',
                                      case.evidence['seconds'], out))
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
